package to.bitkit.services

import com.synonym.paykit.PaykitException
import com.synonym.paykit.PubkyGrantLogout
import com.synonym.paykit.PubkyGrantLogoutReceipt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.services.PaykitSdkOperationLock.Priority
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSdkOperationLockTest {
    @Test
    fun `work a wipe abandoned is rejected once the wipe has ended`() = runTest {
        val lock = PaykitSdkOperationLock()
        lateinit var abandoned: CoroutineContext
        lock.withWalletWipe { abandoned = currentCoroutineContext().minusKey(Job) }

        withContext(abandoned) {
            assertEquals("wallet_wipe_in_progress", assertFailsWith<PaykitException.Storage> { lock.withLock {} }.code)
            assertFailsWith<PaykitException.Storage> { lock.withoutLock {} }
            assertFailsWith<PaykitException.Storage> { lock.checkWipeOwnership() }
        }
        assertEquals("fresh", lock.withLock { "fresh" })
    }

    @Test
    fun `work an earlier wipe abandoned is rejected during the next wipe`() = runTest {
        val lock = PaykitSdkOperationLock()
        lateinit var abandoned: CoroutineContext
        lock.withWalletWipe { abandoned = currentCoroutineContext().minusKey(Job) }

        lock.withWalletWipe {
            withContext(abandoned) { assertFailsWith<PaykitException.Storage> { lock.withLock {} } }
            assertEquals("owner", lock.withLock { "owner" })
        }
    }

    @Test
    fun `key replacement inside remote cleanup prevents later native work but admits local completion`() = runTest {
        val binding = PubkyGrantLogoutReceipt("identity", "homeserver", "original", "bitkit")
        val native = mock<PubkyGrantLogout> { on { binding() }.thenReturn(binding) }
        val logout = PaykitProfileLogout(native, mock()) { true }
        val lock = PaykitSdkOperationLock()
        var localCompletions = 0
        lock.withProfileRemoval({ true }) {
            withContext(logout) {
                lock.withLock {
                    // A provider key replacement can occur while preparing a native operation.
                    logout.revoke()
                    assertFailsWith<IllegalStateException> { lock.checkProfileRemoval() }
                    assertFailsWith<IllegalStateException> { lock.requireProfileRemoval() }
                }
                assertFailsWith<IllegalStateException> {
                    lock.withLock { error("revoked remote work ran") }
                }
            }
            lock.withLock { localCompletions++ }
        }
        assertEquals(1, localCompletions)
    }

    @Test
    fun `admitted outer mutex holder cannot enqueue behind a wipe draining that mutex`() = runTest {
        val admitted = CompletableDeferred<Unit>()
        val continueAcquire = CompletableDeferred<Unit>()
        val outerMutex = Mutex()
        var firstCheck = true
        val lock = PaykitSdkOperationLock {
            if (firstCheck) {
                firstCheck = false
                admitted.complete(Unit)
                continueAcquire.await()
            }
        }
        val oldOperation = async {
            outerMutex.withLock {
                assertFailsWith<PaykitException.Storage> { lock.withLock { error("stale operation executed") } }
            }
        }
        admitted.await()
        val wipe = async {
            lock.withWalletWipe {
                continueAcquire.complete(Unit)
                outerMutex.withLock { }
            }
        }
        withTimeout(1_000) {
            oldOperation.await()
            wipe.await()
        }
    }

    @Test
    fun `a wipe fails within its bound while an operation never releases the lock`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = launch { lock.withLock { releaseHolder.await() } }
        runCurrent()

        assertFailsWith<PaykitWipeLockTimeout> { lock.withWalletWipe(acquireTimeout = 15.seconds) { error("ran") } }

        assertEquals(15.seconds.inWholeMilliseconds, testScheduler.currentTime)
        releaseHolder.complete(Unit)
        holder.join()
        assertEquals("next", lock.withWalletWipe { "next" })
    }

    @Test
    fun `a cancelled wipe hands the granted lock back before a retry`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = launch(UnconfinedTestDispatcher(testScheduler)) { lock.withLock { releaseHolder.await() } }
        val wipe = launch { lock.withWalletWipe(acquireTimeout = 15.seconds) { error("cancelled wipe ran") } }
        runCurrent()

        // The holder grants the lock inline, before the wipe's dispatcher resumes its waiter.
        releaseHolder.complete(Unit)
        assertTrue(holder.isCompleted)
        wipe.cancel()
        wipe.join()

        assertEquals("next", lock.withWalletWipe(acquireTimeout = 15.seconds) { "next" })
    }

    @Test
    fun `queued foreign work cannot resume after a complete removal`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { release.await() } }
        runCurrent()
        val removal = launch { lock.withProfileRemoval({ true }) {} }
        runCurrent()
        var mutations = 0
        val queued = async {
            assertFailsWith<PaykitException.Storage> { lock.withLock { mutations++ } }
        }
        runCurrent()
        release.complete(Unit)
        active.join()
        removal.join()
        queued.await()
        assertEquals(0, mutations)
        lock.withLock { mutations++ }
        assertEquals(1, mutations)
    }

    @Test
    fun `profile removal drains preceding work and excludes foreign mutations until finalization`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val finishRemoval = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        lateinit var oldRemoval: PaykitSdkOperationLock.ProfileRemoval
        val preceding = launch {
            lock.withLock {
                release.await()
                events += "preceding"
            }
        }
        runCurrent()
        val removal = launch {
            lock.withProfileRemoval({ true }) { owner ->
                oldRemoval = owner
                lock.withLock { events += "owned" }
                assertFailsWith<IllegalStateException> { lock.withProfileRemoval({ true }) {} }
                assertFailsWith<IllegalStateException> { lock.withWalletWipe {} }
                finishRemoval.await()
                events += "finalized"
            }
        }
        runCurrent()
        assertTrue(events.isEmpty())
        release.complete(Unit)
        preceding.join()
        runCurrent()
        assertEquals(listOf("preceding", "owned"), events)
        assertFailsWith<PaykitException.Storage> { lock.withLock { events += "foreign" } }
        assertFailsWith<PaykitException.Storage> { lock.withProfileRemoval({ true }) {} }
        assertEquals("public", lock.withoutLock { "public" })
        assertEquals("handle", lock.withPublicReadInitialization { "handle" })
        finishRemoval.complete(Unit)
        removal.join()
        assertFailsWith<PaykitException.Storage> { withContext(oldRemoval) { lock.withLock {} } }
        lock.withLock { events += "fresh" }
        assertEquals(listOf("preceding", "owned", "finalized", "fresh"), events)
    }

    @Test
    fun `wipe revokes profile removal and drains local finalization before taking SDK barrier`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseCleanup = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val removal = launch {
            lock.withProfileRemoval({ true }) {
                try {
                    lock.withLock { events += "native" }
                    CompletableDeferred<Unit>().await()
                } finally {
                    withContext(NonCancellable) {
                        events += "cleanup started"
                        releaseCleanup.await()
                        assertFailsWith<CancellationException> { lock.checkProfileRemoval() }
                        events += "cleanup drained"
                    }
                }
            }
        }
        runCurrent()
        val wipe = launch { lock.withWalletWipe { lock.withLock { events += "wipe" } } }
        runCurrent()
        assertEquals(listOf("native", "cleanup started"), events)
        assertFalse(wipe.isCompleted)
        assertFailsWith<PaykitException.Storage> { lock.withLock {} }
        releaseCleanup.complete(Unit)
        removal.join()
        wipe.join()
        assertEquals(listOf("native", "cleanup started", "cleanup drained", "wipe"), events)
        lock.withLock {}
    }

    @Test
    fun `changed owner rejects the next mutation after a suspended read`() = runTest {
        val lock = PaykitSdkOperationLock()
        val read = CompletableDeferred<Unit>()
        var current = true
        var mutations = 0
        val removal = async {
            assertFailsWith<PaykitException.Storage> {
                lock.withProfileRemoval({ current }) {
                    lock.withLock {
                        read.await()
                        lock.checkProfileRemoval()
                        mutations++
                    }
                }
            }
        }
        runCurrent()
        current = false
        read.complete(Unit)
        assertEquals("profile_removal_obsolete", removal.await().code)
        assertEquals(0, mutations)
        lock.withLock {}
    }

    @Test
    fun `replacing coroutine Job cannot admit a cancelled removal mutation`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        var rejected = false
        val removal = launch {
            lock.withProfileRemoval({ true }) {
                withContext(NonCancellable) {
                    release.await()
                    assertFailsWith<CancellationException> { lock.withLock { error("cancelled mutation ran") } }
                    rejected = true
                }
            }
        }
        runCurrent()
        removal.cancel()
        assertFalse(removal.isCompleted)
        assertFailsWith<PaykitException.Storage> { lock.withLock {} }
        release.complete(Unit)
        removal.join()
        assertTrue(rejected)
        lock.withLock {}
    }

    @Test
    fun `interactive work overtakes only queued publication with bounded fairness`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val active = launch {
            lock.withLock(Priority.Background) {
                events.add("active")
                release.await()
            }
        }
        runCurrent()
        val priorities = listOf(
            Priority.Background,
            Priority.Background,
            Priority.Interactive,
            Priority.Interactive,
            Priority.Interactive,
            Priority.Interactive,
        )
        val queued = priorities.mapIndexed { index, priority ->
            launch { lock.withLock(priority) { events.add(index.toString()) } }.also { runCurrent() }
        }
        assertEquals(listOf("active"), events)
        release.complete(Unit)
        active.join()
        queued.forEach { it.join() }
        assertEquals(listOf("active", "2", "3", "4", "0", "5", "1"), events)
        lock.withLock {}
    }

    @Test
    fun `interactive work cannot cross an ordered operation`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { release.await() } }
        runCurrent()
        val events = mutableListOf<Int>()
        val priorities = listOf(
            Priority.Background,
            Priority.Interactive,
            Priority.Ordered,
            Priority.Background,
            Priority.Interactive,
        )
        val queued = priorities.mapIndexed { index, priority ->
            launch { lock.withLock(priority) { events.add(index) } }.also { runCurrent() }
        }
        release.complete(Unit)
        active.join()
        queued.forEach { it.join() }
        assertEquals(listOf(1, 0, 2, 4, 3), events)
    }

    @Test
    fun `cancellation after priority handoff releases the lock to publication`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val active = launch(UnconfinedTestDispatcher(testScheduler)) { lock.withLock { release.await() } }
        val background = async { lock.withLock(Priority.Background) { "published" } }
        val interactive = async { lock.withLock(Priority.Interactive) { error("cancelled operation ran") } }
        runCurrent()

        release.complete(Unit)
        assertTrue(active.isCompleted)
        interactive.cancel()
        assertFailsWith<CancellationException> { interactive.await() }
        assertEquals("published", background.await())
        lock.withLock {}
    }

    @Test
    fun `public reads do not block mutation but reject results across wallet wipe`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseRead = CompletableDeferred<Unit>()
        val read = async {
            assertFailsWith<PaykitException.Storage> {
                lock.withoutLock { releaseRead.await() }
            }
        }
        runCurrent()
        lock.withLock { }
        lock.withWalletWipe {
            assertEquals("cleanup", lock.withoutLock { "cleanup" })
        }
        releaseRead.complete(Unit)
        assertEquals("wallet_wipe_in_progress", read.await().code)
        assertEquals("fresh", lock.withoutLock { "fresh" })
    }

    @Test
    fun `wipe drains active work rejects queued work and permits cleanup and fresh work`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseActive = CompletableDeferred<Unit>()
        val releaseWipe = CompletableDeferred<Unit>()
        val wipeStarted = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val active = launch {
            lock.withLock {
                events.add("active")
                releaseActive.await()
            }
        }
        runCurrent()
        val queued = listOf(Priority.Background, Priority.Interactive).map { priority ->
            async {
                assertFailsWith<PaykitException.Storage> { lock.withLock(priority) { events.add("stale") } }
            }
        }
        runCurrent()
        val wipe = launch {
            lock.withWalletWipe {
                lock.withLock { events.add("cleanup") }
                wipeStarted.complete(Unit)
                releaseWipe.await()
            }
        }
        runCurrent()
        assertFalse(wipeStarted.isCompleted)
        assertFailsWith<PaykitException.Storage> { lock.withLock { events.add("poll") } }
        releaseActive.complete(Unit)
        runCurrent()
        assertTrue(wipeStarted.isCompleted)
        queued.forEach { assertEquals("wallet_wipe_in_progress", it.await().code) }
        releaseWipe.complete(Unit)
        active.join()
        wipe.join()
        lock.withLock { events.add("fresh") }
        assertEquals(listOf("active", "cleanup", "fresh"), events)
    }

    @Test
    fun `failed or cancelled wipe releases admission without admitting old queued work`() = runTest {
        val lock = PaykitSdkOperationLock()
        assertFailsWith<IllegalStateException> {
            lock.withWalletWipe { error("cleanup failed") }
        }
        val releaseActive = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { releaseActive.await() } }
        runCurrent()
        val queued = async { assertFailsWith<PaykitException.Storage> { lock.withLock {} } }
        runCurrent()
        val wipe = launch { lock.withWalletWipe { error("cancelled wipe ran") } }
        runCurrent()
        wipe.cancel()
        wipe.join()
        releaseActive.complete(Unit)
        active.join()
        queued.await()
        var ran = false
        lock.withLock { ran = true }
        assertTrue(ran)
    }

    @Test
    fun `unlocked work skips the lock but not wipe admission`() = runTest {
        val lock = PaykitSdkOperationLock()
        val releaseActive = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { releaseActive.await() } }
        runCurrent()
        assertEquals("unlocked", lock.withoutLock { "unlocked" })

        val releaseOvertaken = CompletableDeferred<Unit>()
        val overtaken = async {
            assertFailsWith<PaykitException.Storage> { lock.withoutLock { releaseOvertaken.await() } }
        }
        runCurrent()
        val releaseWipe = CompletableDeferred<Unit>()
        val wipe = launch {
            lock.withWalletWipe {
                assertEquals("owner", lock.withoutLock { "owner" })
                releaseWipe.await()
            }
        }
        runCurrent()
        assertFailsWith<PaykitException.Storage> { lock.withoutLock { error("unlocked work ran during wipe") } }
        releaseOvertaken.complete(Unit)
        assertEquals("wallet_wipe_in_progress", overtaken.await().code)

        releaseActive.complete(Unit)
        releaseWipe.complete(Unit)
        active.join()
        wipe.join()
        assertEquals("fresh", lock.withoutLock { "fresh" })
    }

    @Test
    fun `revoked admission fails queued work at the lock and admits later work once the wipe ends`() = runTest {
        val lock = PaykitSdkOperationLock()
        val holder = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { holder.await() } }
        runCurrent()
        var ran = false
        val queued = async { assertFailsWith<PaykitException.Storage> { lock.withLock { ran = true } } }
        runCurrent()

        lock.revokeAdmittedOperations()
        holder.complete(Unit)
        active.join()

        assertTrue(queued.await().isWalletWipeInProgress())
        assertFalse(ran)
        lock.endWipeStart()
        assertEquals(1, lock.withLock { 1 })
    }

    @Test
    fun `a starting wipe refuses new calls until its barrier but admits its own setup`() = runTest {
        val lock = PaykitSdkOperationLock()
        val holder = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { holder.await() } }
        runCurrent()

        lock.revokeAdmittedOperations()
        // A call that arrives after the revoke would otherwise take the lock ahead of the wipe's barrier.
        assertTrue(assertFailsWith<PaykitException.Storage> { lock.withLock {} }.isWalletWipeInProgress())
        assertTrue(assertFailsWith<PaykitException.Storage> { lock.withoutLock {} }.isWalletWipeInProgress())
        val setup = async { lock.withWipeSetup { lock.withLock { "setup" } } }
        runCurrent()
        holder.complete(Unit)
        active.join()
        assertEquals("setup", setup.await())

        assertEquals("wiped", lock.withWalletWipe { "wiped" })
        assertEquals(1, lock.withLock { 1 })
    }

    @Test
    fun `a wipe that stops before its barrier reopens admission`() = runTest {
        val lock = PaykitSdkOperationLock()

        lock.revokeAdmittedOperations()
        assertTrue(assertFailsWith<PaykitException.Storage> { lock.withLock {} }.isWalletWipeInProgress())
        lock.endWipeStart()

        assertEquals(1, lock.withLock { 1 })
    }

    @Test
    fun `cancelled queued operation never executes`() = runTest {
        val lock = PaykitSdkOperationLock()
        val release = CompletableDeferred<Unit>()
        val active = launch { lock.withLock { release.await() } }
        runCurrent()
        val queued = Priority.entries.map { priority ->
            async { lock.withLock(priority) { error("cancelled operation ran") } }
        }
        runCurrent()
        queued.forEach { it.cancel() }
        release.complete(Unit)
        active.join()
        queued.forEach { assertFailsWith<CancellationException> { it.await() } }
        lock.withLock {}
    }
}
