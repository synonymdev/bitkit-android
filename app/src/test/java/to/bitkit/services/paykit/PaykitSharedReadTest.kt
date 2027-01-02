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
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    fun `lists of one read are read once for all, and each counts as read once it was asked for`() = test {
        var news = 0L
        var reads = 0
        val answer = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        val both = read({ news }) {
            answer.await()
            (++reads).let { it to -it }
        }
        val first = both.part({ emptyList() }) { it.first }
        val second = both.part({ emptyList() }) { it.second }
        val asked = listOf(async { first.of(wallet) }, async { second.of(wallet) })
        runCurrent()
        answer.complete(Unit)
        assertEquals(listOf(1, -1), asked.map { it.await() })

        news++
        assertEquals(2, first.of(wallet))
        assertEquals(listOf(-2, -2), List(2) { second.of(wallet) })
        assertEquals(2, reads)
        assertEquals(2 to -2, both.currentValue)
        news++
        assertFalse(both.hasBegun)
        assertNull(both.currentValue)

        listOf(both, first, second).forEach { it.forget() }
        assertFalse(both.hasBegun)
        first.of(wallet)
        assertTrue(both.hasBegun)
        assertTrue(first.wasRead)
        assertFalse(second.wasRead)
    }

    @Test
    fun `a list never read waits for no allowance though another one of its read was`() = test {
        var news = 0L
        val wallet = mock<NativeWallet>()
        val both = read({ news }) { news }
        val first = both.part({ emptyList() }) { it }
        val second = both.part({ emptyList() }) { it }
        first.of(wallet)
        news++
        awaited.expectAutomatic()

        val waiting = async { readingForList { first.of(wallet) } }
        val shown = async { readingForList { second.of(wallet) } }
        runCurrent()

        assertTrue(waiting.isActive)
        assertEquals(1L, shown.await())
        awaited.endAutomatic()
        assertEquals(1L, waiting.await())
    }

    @Test
    fun `a list read for another one is read anew once something in it expired, also after that failed`() = test {
        var nowMs = 1L
        var reads = 0
        var error: AppError? = null
        val wallet = mock<NativeWallet>()
        val both = read(nowMs = { nowMs }) {
            error?.let { throw it }
            ++reads
        }
        val first = both.part({ emptyList() }) { it }
        val second = both.part({ listOf(3L) }) { it }
        val third = both.part({ listOf(3L) }) { it }
        first.of(wallet)
        nowMs = 2L
        assertEquals(1 to 1L, second.timed(wallet).let { it.value to it.atMs })
        nowMs = 3L
        assertEquals(1, second.of(wallet), "Its own read has that told")

        error = AppError("no answer")
        assertFailsWith<AppError> { third.of(wallet) }
        assertFalse(third.wasRead)
        error = null
        repeat(2) { assertEquals(2 to 3L, third.timed(wallet).let { it.value to it.atMs }) }
        assertEquals(2, first.of(wallet), "All go by the read made last")
    }

    @Test
    fun `a list nobody waited for to the end isn't read by the read of another one`() = test {
        var nowMs = 1L
        var reads = 0
        val answer = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        val both = read(nowMs = { nowMs }) {
            answer.await()
            ++reads
        }
        val first = both.part({ emptyList() }) { it }
        val second = both.part({ listOf(3L) }) { it }
        val asked = async { first.of(wallet) }
        runCurrent()
        val givenUp = launch { second.of(wallet) }
        runCurrent()

        givenUp.cancel()
        answer.complete(Unit)
        assertEquals(1, asked.await())
        runCurrent()

        assertFalse(second.wasRead)
        nowMs = 3L
        assertEquals(2, second.of(wallet))
    }

    @Test
    fun `who gives up while another list of the same read is read starts none of its own`() = test {
        for (fails in listOf(true, false)) {
            val under = ReadUnderWay(fails)
            val second = launch { under.second.of(under.wallet) }
            runCurrent()

            second.cancel()
            under.end()

            assertEquals(1, under.reads, "fails: $fails")
            assertEquals(2, under.first.of(under.wallet))
        }
    }

    @Test
    fun `a payment that begins while another list of the same read is read goes before what waits for that`() = test {
        for (fails in listOf(true, false)) {
            val under = ReadUnderWay(fails)
            val screen = async { readingForList { under.second.of(under.wallet) } }
            val prepared = async { under.second.prepare(under.wallet) }
            runCurrent()
            val answer = CompletableDeferred<Unit>()
            val payment = launch { awaited.during(isShown = { true }) { answer.await() } }
            runCurrent()

            under.end()

            assertEquals(1, under.reads, "fails: $fails")
            assertTrue(screen.isActive)
            assertTrue(prepared.isCompleted)
            assertEquals(2, under.first.of(under.wallet), "Who decides something gets its turn meanwhile")
            assertTrue(screen.isActive)

            answer.complete(Unit)
            payment.join()
            assertEquals(2, screen.await())
            assertEquals(2, under.reads)
        }
    }

    /** One read of two lists, begun for the [first]. It fails or, if it doesn't, more news comes during it. */
    private inner class ReadUnderWay(private val fails: Boolean) {
        val wallet = mock<NativeWallet>()
        var reads = 0
            private set
        private var news = 0L
        private val answer = CompletableDeferred<Unit>()
        private val both = read({ news }) {
            val read = ++reads
            answer.await()
            if (fails && read == 1) throw AppError("no answer")
            read
        }
        val first = both.part({ emptyList() }) { it }
        val second = both.part({ emptyList() }) { it }

        private val asked = CoroutineScope(testDispatcher + SupervisorJob()).async { first.of(wallet) }

        suspend fun end() {
            if (!fails) news++
            answer.complete(Unit)
            asked.join()
            testDispatcher.scheduler.runCurrent()
        }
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

        assertEquals(1, sut.of(wallet))
        assertTrue(screen.isActive)
        assertEquals(1, readingForList { sut.of(wallet) }, "What was read since the last news needs no other read")
        news++
        val later = async { readingForList { sut.of(wallet) } }
        runCurrent()
        assertTrue(later.isActive)

        answer.complete(Unit)
        payment.join()
        assertEquals(listOf(2, 2), listOf(screen.await(), later.await()))
        assertEquals(listOf(false, false), marks, "The others who get this read asked for more than a list")
    }
}
