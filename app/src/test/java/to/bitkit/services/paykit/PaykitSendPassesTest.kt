package to.bitkit.services.paykit

import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSendPassesTest {
    private val sut = PaykitSendPasses()

    @Test
    fun `the first pass follows the first read, and later ones come after growing pauses`() = runTest {
        val passes = passes()
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), passes)

        sut.onRead(report(1uL))
        val start = currentTime
        advanceTimeBy(18.minutes)

        assertEquals(listOf(0, 1, 3, 7, 12, 17).map { start + it.minutes.inWholeMilliseconds }, passes)
    }

    @Test
    fun `news and a change in the app start a pass at once, and the pauses anew`() = runTest {
        sut.onRead(report(1uL))
        val passes = passes()
        advanceTimeBy(5.minutes)
        assertEquals(minutes(0, 1, 3), passes)

        sut.onRead(report(2uL))
        advanceTimeBy(2.minutes)
        assertEquals(minutes(0, 1, 3, 5, 6), passes)

        sut.ask()
        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals(minutes(0, 1, 3, 5, 6, 7, 8), passes)
    }

    @Test
    fun `a read that brought nothing starts no pass, unless one failed before it`() = runTest {
        sut.onRead(report(1uL))
        val passes = passes()
        advanceTimeBy(30.seconds)

        sut.onRead(report(1uL))
        advanceTimeBy(10.seconds)
        assertEquals(minutes(0), passes)

        sut.askAfterRead()
        sut.onRead(report(1uL))
        runCurrent()
        assertEquals(2, passes.size)
    }

    @Test
    fun `what is asked for during a pass follows it in one more`() = runTest {
        val sent = CompletableDeferred<Unit>()
        var passes = 0
        backgroundScope.launch {
            sut.run {
                passes++
                sent.await()
            }
        }
        sut.ask()
        runCurrent()

        repeat(3) { sut.ask() }
        runCurrent()
        assertEquals(1, passes)

        sent.complete(Unit)
        runCurrent()
        assertEquals(2, passes)
    }

    @Test
    fun `a pass that waits for a contact who can't be reached goes on beside the next, until the wallet closes`() =
        runTest {
            val reached = CompletableDeferred<Unit>()
            var passes = 0
            val ended = mutableListOf<Int>()
            val running = backgroundScope.launch {
                sut.run {
                    val pass = ++passes
                    if (pass != 2) reached.await()
                    ended += pass
                }
            }
            sut.ask()
            runCurrent()

            sut.ask()
            advanceTimeBy(3.seconds)
            assertEquals(1, passes)
            runCurrent()
            assertEquals(listOf(2), ended)

            reached.complete(Unit)
            runCurrent()
            assertEquals(listOf(2, 1), ended)

            running.cancelAndJoin()
            sut.ask()
            runCurrent()
            assertEquals(2, passes)
        }

    @Test
    fun `a pass stops waiting for contacts who stay silent, so passes don't pile up`() = runTest {
        var ended = 0
        backgroundScope.launch {
            sut.run {
                try {
                    awaitCancellation()
                } finally {
                    ended++
                }
            }
        }
        sut.ask()

        advanceTimeBy(1.minutes)
        assertEquals(0, ended)
        runCurrent()
        assertEquals(1, ended)
    }

    @Test
    fun `what is asked for before a pass begins to send goes out with it`() = runTest {
        val listsRead = CompletableDeferred<Unit>()
        var passes = 0
        backgroundScope.launch { sut.run(before = { listsRead.await() }) { passes++ } }
        sut.ask()
        runCurrent()

        sut.ask()
        listsRead.complete(Unit)
        runCurrent()

        assertEquals(1, passes)
    }

    private fun minutes(vararg minutes: Int) = minutes.map { it.minutes.inWholeMilliseconds }

    /** The moments the passes began at. */
    private fun TestScope.passes(): List<Long> {
        val passes = mutableListOf<Long>()
        backgroundScope.launch { sut.run { passes += currentTime } }
        return passes
    }

    private fun report(sequence: ULong) = mock<WalletReceiveReport> { on { this.sequence } doReturn sequence }
}
