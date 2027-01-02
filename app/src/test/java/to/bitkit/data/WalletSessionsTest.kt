package to.bitkit.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.junit.Test
import to.bitkit.ext.runSuspendCatching
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WalletSessionsTest : BaseUnitTest() {
    private val sut = WalletSessions()

    @Test
    fun `end stops running work and leaves its caller running`() = test {
        val work = async { runCatching { sut.bound { awaitCancellation() } } }

        sut.end()

        assertTrue(work.await().exceptionOrNull() is WalletSessionEnded)
    }

    @Test
    fun `work of an ended session never moves to the next one`() = test {
        val wiped = sut.current
        sut.end()
        sut.open()

        assertNotEquals(wiped.id, sut.current.id)
        assertFailsWith<WalletSessionEnded> { sut.within(wiped) { } }
        sut.bound { assertSame(sut.current, WalletSession.ofCaller) }
        assertNull(WalletSession.ofCaller)
    }

    @Test
    fun `follow-up work belongs to the wallet of the work that launched it`() = test {
        val finish = CompletableDeferred<Unit>()
        var hasFollowUpRun = false
        val work = async {
            runCatching {
                sut.bound {
                    withContext(NonCancellable) { finish.await() }
                    sut.launchIn(this@test) { hasFollowUpRun = true }
                }
            }
        }

        sut.end()
        sut.open()
        finish.complete(Unit)
        work.await()

        assertFalse(hasFollowUpRun)
    }

    @Test
    fun `launched work that meets the wipe ends as cancelled`() = test {
        val wiped = sut.current
        sut.end()
        sut.open()
        var cause: Throwable? = null

        sut.launchIn(this) { sut.within(wiped) { } }.invokeOnCompletion { cause = it }

        assertIs<CancellationException>(cause)
    }

    @Test
    fun `stopped work never handles the wipe as a failure`() = test {
        val finish = CompletableDeferred<Unit>()
        var hasFailed = false
        val work = sut.launchIn(this) {
            runCatching {
                withContext(NonCancellable) {
                    finish.await()
                    runSuspendCatching { WalletSession.requireCallerActive() }.onFailure { hasFailed = true }
                }
            }
            runSuspendCatching { WalletSession.requireCallerActive() }.onFailure { hasFailed = true }
            sut.boundResult { Result.success(Unit) }.onFailure { hasFailed = true }
        }

        sut.end()
        finish.complete(Unit)
        work.join()

        assertFalse(hasFailed)
    }

    @Test
    fun `awaitOver waits for work that does not stop at once`() = test {
        val finish = CompletableDeferred<Unit>()
        val work = async { runCatching { sut.bound { withContext(NonCancellable) { finish.await() } } } }
        sut.end()

        assertFalse(sut.awaitOver(1.seconds))
        finish.complete(Unit)
        work.await()

        assertTrue(sut.awaitOver(1.seconds))
    }

    @Test
    fun `open keeps the session of a wallet that was never wiped`() {
        val session = sut.current

        sut.open()

        assertEquals(session.id, sut.current.id)
    }

    @Test
    fun `a wiped wallet's late write leaves the store as it was`() = test {
        val store = InMemoryDataStore("next wallet").boundToWallet()

        assertFailsWith<WalletSessionEnded> {
            sut.bound {
                withContext(NonCancellable) {
                    sut.end()
                    store.updateData { "wiped wallet" }
                }
            }
        }

        store.updateData { it.also { stored -> assertEquals("next wallet", stored) } }
    }
}
