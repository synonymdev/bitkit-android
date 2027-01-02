package to.bitkit.services.paykit

import com.synonym.paykit.HomeserverException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.After
import org.junit.Test
import to.bitkit.async.newSingleThreadDispatcher
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PaykitCallTest {
    private val dispatcher = newSingleThreadDispatcher("app")
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    @After
    fun tearDown() = dispatcher.close()

    @Test
    fun `a call Paykit gives up ends at once and is cancelled on a thread of the app`() {
        val started = CountDownLatch(1)
        val cancelledOn = CompletableFuture<String>()
        val hasReturned = CountDownLatch(1)
        // Paykit's bindings start a call on the default dispatcher and cancel it on a thread of Paykit.
        val call = CoroutineScope(Dispatchers.Default).launch {
            runPaykitCall(scope) {
                suspendCancellableCoroutine<Unit> {
                    it.invokeOnCancellation {
                        cancelledOn.complete(Thread.currentThread().name)
                        hasReturned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    }
                    started.countDown()
                }
            }
        }
        val hasEnded = CountDownLatch(1)
        call.invokeOnCompletion { hasEnded.countDown() }
        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        val paykit = thread(name = "paykit") { call.cancel() }

        assertEquals("app-queue", cancelledOn.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).substringBefore(" @"))
        // The call's own cancel still runs, and neither Paykit's thread nor its call waits for it.
        paykit.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS) / 2)
        assertTrue(!paykit.isAlive && hasEnded.await(TIMEOUT_SECONDS / 2, TimeUnit.SECONDS))
        hasReturned.countDown()
    }

    @Test
    fun `a call given up before it ran never runs`() {
        val release = CountDownLatch(1)
        var hasRun = false
        scope.launch { release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        val call = CoroutineScope(Dispatchers.Unconfined).launch { runPaykitCall(scope) { hasRun = true } }

        call.cancel()
        release.countDown()

        runBlocking { scope.launch {}.join() }
        assertEquals(false, hasRun)
    }

    @Test
    fun `a call returns its answer or its error`() = runBlocking {
        assertEquals(1, runPaykitCall(scope) { 1 })
        assertFailsWith<HomeserverException.Refused> { runPaykitCall(scope) { throw HomeserverException.Refused() } }
        Unit
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
