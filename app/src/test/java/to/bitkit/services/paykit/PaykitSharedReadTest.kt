package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSharedReadTest : BaseUnitTest() {
    private val awaited = PaykitAwaitedPayments(CoroutineScope(testDispatcher + SupervisorJob()))

    private fun <T> read(
        news: () -> Long = { 0L },
        nowMs: () -> Long = { 0L },
        read: suspend (NativeWallet) -> T,
    ) = PaykitSharedRead(CoroutineScope(testDispatcher + SupervisorJob()), news, nowMs, awaited, read)

    @Test
    fun `who gives up while waiting for another read starts none of its own`() = test {
        var news = 0L
        var reads = 0
        val answer = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        val sut = read({ news }, { 0L }) {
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
        val sut = read(nowMs = { nowMs }) { ++reads }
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
        val sut = read(nowMs = { nowMs }) {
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

    @Test
    fun `what can wait does so for ten seconds in all, however many payments allowances are about to make`() = test {
        var news = 0L
        val wallet = mock<NativeWallet>()
        val sut = read({ news }) { news }
        sut.of(wallet)
        news++
        awaited.expectAutomatic()
        val first = CompletableDeferred<Unit>()
        launch { awaited.duringPass { first.await() } }
        val waiting = listOf(
            async { readingForList { sut.of(wallet) } },
            async { readingForReminders { sut.of(wallet) } },
            async { awaited.awaitNoAutomatic() },
        )
        advanceTimeBy(6.seconds)
        // The next one is there before the first one ends.
        awaited.expectAutomatic()
        first.complete(Unit)
        advanceTimeBy(4.seconds - 1.milliseconds)
        assertTrue(awaited.isAutomaticFirst && waiting.all { it.isActive })

        advanceTimeBy(1.milliseconds)
        runCurrent()

        assertTrue(awaited.isAutomaticFirst && waiting.all { it.isCompleted })
        awaited.endAutomatic()
    }

    @Test
    fun `the rest goes on once a pass began its last payment, but for one that arrived since`() = test {
        val first = CompletableDeferred<Unit>()
        awaited.expectAutomatic()
        val pass = launch { awaited.duringPass { first.await() } }
        runCurrent()
        awaited.noteMoreInPass { true }
        awaited.onBeganInPass()
        assertTrue(awaited.isAutomaticFirst, "Another payment of the pass follows")
        awaited.noteMoreInPass { false }
        awaited.onBeganInPass()
        assertFalse(awaited.isAutomaticFirst)

        awaited.expectAutomatic()
        awaited.onBeganInPass()
        assertTrue(awaited.isAutomaticFirst)

        awaited.endAutomatic()
        assertFalse(awaited.isAutomaticFirst)
        first.complete(Unit)
        pass.join()
    }

    @Test
    fun `who decides by a list gets it at once while a payment by hand has it wait for a screen`() = test {
        var news = 0L
        val marks = mutableListOf<Boolean>()
        val wallet = mock<NativeWallet>()
        val sut = read({ news }) {
            marks += isReadingForList()
            marks.size
        }
        val answer = CompletableDeferred<Unit>()
        val payment = launch { awaited.during(isShown = { true }) { answer.await() } }
        runCurrent()
        val screen = async { readingForList { sut.of(wallet) } }
        runCurrent()
        assertTrue(awaited.isAnyByHandOrOpen)

        assertEquals(1, sut.of(wallet))
        assertTrue(screen.isActive)
        assertEquals(1, readingForList { sut.of(wallet) }, "What was read since the last news needs no other read")
        news++
        val later = async { readingForList { sut.of(wallet) } }
        runCurrent()
        assertTrue(later.isActive)

        answer.complete(Unit)
        payment.join()
        assertFalse(awaited.isAnyByHandOrOpen)
        assertEquals(listOf(2, 2), listOf(screen.await(), later.await()))
        assertEquals(listOf(false, false), marks, "The others who get this read asked for more than a list")
    }
}
