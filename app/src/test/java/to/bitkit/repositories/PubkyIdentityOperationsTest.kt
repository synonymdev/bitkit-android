package to.bitkit.repositories

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import to.bitkit.ext.WipeDrainTimeout
import to.bitkit.ext.runSuspendCatching
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PubkyIdentityOperationsTest {
    @Test
    fun `a stalled restore fails wipe admission before local work and permits a retry`() = runTest {
        val operations = PubkyIdentityOperations()
        val release = CompletableDeferred<Unit>()
        val restore = launch {
            runSuspendCatching {
                operations.transition(cancelOnWipe = true) {
                    withContext(NonCancellable) { release.await() }
                }
            }
        }
        runCurrent()

        assertFailsWith<WipeDrainTimeout> { operations.wipe { error("cleanup began") } }
        release.complete(Unit)
        restore.join()
        assertTrue(operations.wipe { true })
    }

    @Test
    fun `a wipe ends what it began after it fails as well as after it succeeds`() = runTest {
        var began = 0
        var ended = 0
        val operations = PubkyIdentityOperations(beforeWipeDrain = { began++ }, afterWipe = { ended++ })

        operations.wipe {}
        assertFailsWith<IllegalStateException> { operations.wipe { error("wipe failed") } }

        assertEquals(2, began)
        assertEquals(2, ended)
    }

    @Test
    fun `removal excludes identity replacement through local completion`() = runTest {
        val operations = PubkyIdentityOperations()
        val local = CompletableDeferred<Unit>()
        var writes = 0
        val removal = launch {
            operations.remove {
                operations.transition { writes++ }
                local.await()
            }
        }
        runCurrent()
        assertFailsWith<PubkyIdentityBusy> { operations.transition { writes++ } }
        assertFailsWith<PubkyIdentityBusy> { operations.remove { writes++ } }
        assertEquals(1, writes)
        local.complete(Unit)
        removal.join()
        operations.transition { writes++ }
        assertEquals(2, writes)
    }

    @Test
    fun `concurrent transition tails finish before removal can start`() = runTest {
        val operations = PubkyIdentityOperations()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val a = launch { operations.transition { first.await() } }
        val b = launch { operations.transition { second.await() } }
        runCurrent()
        first.complete(Unit)
        a.join()
        assertFailsWith<PubkyIdentityBusy> { operations.remove {} }
        second.complete(Unit)
        b.join()
        operations.remove {}
    }

    @Test
    fun `wipe revokes removal and drains noncancellable local cleanup before reset`() = runTest {
        val operations = PubkyIdentityOperations()
        val local = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val removal = launch {
            operations.remove {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        local.await()
                        operations.transition { events += "local" }
                    }
                }
            }
        }
        runCurrent()
        val wipe = launch { operations.wipe { operations.transition { events += "wipe" } } }
        try {
            runCurrent()
            assertFalse(wipe.isCompleted)
            assertFailsWith<PubkyIdentityBusy> { operations.transition {} }
            assertFailsWith<PubkyIdentityBusy> { operations.remove {} }
            local.complete(Unit)
            removal.join()
            wipe.join()
            assertEquals(listOf("local", "wipe"), events)
            operations.transition {}
        } finally {
            local.complete(Unit)
            removal.cancel()
            wipe.cancel()
        }
    }

    @Test
    fun `wipe drains an admitted transition rollback and rejects new identity work`() = runTest {
        val operations = PubkyIdentityOperations()
        val rollback = CompletableDeferred<Unit>()
        var restored = false
        val transition = launch {
            operations.transition {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        rollback.await()
                        operations.transition { restored = true }
                    }
                }
            }
        }
        runCurrent()
        transition.cancel()
        val wipe = launch { operations.wipe { assertTrue(restored) } }
        try {
            runCurrent()
            assertFalse(wipe.isCompleted)
            assertFailsWith<PubkyIdentityBusy> { operations.remove {} }
            rollback.complete(Unit)
            transition.join()
            wipe.join()
        } finally {
            rollback.complete(Unit)
            transition.cancel()
            wipe.cancel()
        }
    }

    @Test
    fun `wipe cancels an admitted session restore and its caller sees busy`() = runTest {
        val operations = PubkyIdentityOperations()
        var outcome: Result<Unit>? = null
        val restore = launch {
            outcome = runSuspendCatching { operations.transition(cancelOnWipe = true) { awaitCancellation() } }
        }
        runCurrent()
        var wiped = false
        val wipe = launch { operations.wipe { wiped = true } }
        runCurrent()
        restore.join()
        wipe.join()

        assertTrue(wiped)
        assertTrue(outcome?.exceptionOrNull() is PubkyIdentityBusy)
    }

    @Test
    fun `wipe still drains an ordinary transition next to a cancelled restore`() = runTest {
        val operations = PubkyIdentityOperations()
        val save = CompletableDeferred<Unit>()
        var saved = false
        var outcome: Result<Unit>? = null
        val restore = launch {
            outcome = runSuspendCatching { operations.transition(cancelOnWipe = true) { awaitCancellation() } }
        }
        val transition = launch {
            operations.transition {
                save.await()
                saved = true
            }
        }
        runCurrent()
        val wipe = launch { operations.wipe { assertTrue(saved) } }
        try {
            runCurrent()
            assertTrue(restore.isCompleted)
            assertIs<PubkyIdentityBusy>(outcome?.exceptionOrNull())
            assertFalse(wipe.isCompleted)
            save.complete(Unit)
            transition.join()
            wipe.join()
        } finally {
            save.complete(Unit)
            transition.cancel()
            wipe.cancel()
        }
    }

    @Test
    fun `a failed wipe that cancelled a restore lets the restore run again`() = runTest {
        var retries = 0
        val operations = PubkyIdentityOperations(afterInterruptedRestore = { retries++ })
        val restore = launch {
            runSuspendCatching { operations.transition(cancelOnWipe = true) { awaitCancellation() } }
        }
        runCurrent()
        val wipe = runSuspendCatching { operations.wipe { error("stop failed") } }
        restore.join()

        assertIs<IllegalStateException>(wipe.exceptionOrNull())
        assertEquals(1, retries)
        assertEquals(Unit, operations.transition(cancelOnWipe = true) {})
    }

    @Test
    fun `a failed wipe retries a restore it refused while wiping`() = runTest {
        var retries = 0
        val operations = PubkyIdentityOperations(afterInterruptedRestore = { retries++ })
        val stop = CompletableDeferred<Unit>()
        val wipe = launch {
            runSuspendCatching {
                operations.wipe {
                    stop.await()
                    error("stop failed")
                }
            }
        }
        runCurrent()
        assertFailsWith<PubkyIdentityBusy> { operations.transition(cancelOnWipe = true) {} }
        stop.complete(Unit)
        wipe.join()

        assertEquals(1, retries)
    }

    @Test
    fun `a wipe retries no restore when it completes or cancelled none`() = runTest {
        var retries = 0
        val operations = PubkyIdentityOperations(afterInterruptedRestore = { retries++ })
        val restore = launch {
            runSuspendCatching { operations.transition(cancelOnWipe = true) { awaitCancellation() } }
        }
        runCurrent()
        operations.wipe {}
        restore.join()
        runSuspendCatching { operations.wipe { error("stop failed") } }

        assertEquals(0, retries)
    }

    @Test
    fun `a restore cancelled by its own caller stays cancelled`() = runTest {
        val operations = PubkyIdentityOperations()
        var error: Throwable? = null
        val restore = launch {
            try {
                operations.transition(cancelOnWipe = true) { awaitCancellation() }
            } catch (e: Throwable) {
                error = e
                throw e
            }
        }
        runCurrent()
        restore.cancel()
        restore.join()

        assertIs<CancellationException>(error)
    }

    @Test
    fun `ended context cannot authorize later work and nested wipe cannot self-deadlock`() = runTest {
        val operations = PubkyIdentityOperations()
        lateinit var ended: CoroutineContext
        operations.remove {
            ended = currentCoroutineContext()
            assertFailsWith<IllegalStateException> { operations.wipe {} }
        }
        // Preserve the context element but use the current active Job for this deliberately stale continuation.
        withContext(ended.minusKey(kotlinx.coroutines.Job)) {
            assertFailsWith<IllegalStateException> { operations.transition {} }
        }
        operations.remove {}
    }
}
