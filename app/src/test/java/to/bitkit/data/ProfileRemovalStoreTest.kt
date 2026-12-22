package to.bitkit.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileRemovalStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `wallet reset admission distinguishes profile cleanup and survives datastore restart`() = runTest {
        val file = folder.newFile("wallet-reset").also { it.delete() }
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = owner) { file })
        val id = UUID.randomUUID().toString()
        store.withAccess(id) { store.begin(id) }
        assertEquals(WalletResetRecovery.Clear, store.walletResetRecovery.first())
        store.requireWalletAvailable()
        store.withAccess(id, ProfileRemovalScope.WALLET_WIPE) { store.begin(id) }
        requireNotNull(owner.coroutineContext[Job]).cancelAndJoin()
        val restarted = ProfileRemovalStore(
            DataStoreFactory.create(ProfileRemovalSerializer, scope = backgroundScope) { file }
        )
        assertEquals(WalletResetRecovery.Pending(id), restarted.walletResetRecovery.first())
        assertFailsWith<ProfileRemovalPending> { restarted.requireWalletAvailable() }
        restarted.requirePendingWalletReset(id)
    }

    @Test
    fun `unreadable reset admission remains unavailable until an explicit read succeeds`() = runTest {
        var readable = false
        val store = ProfileRemovalStore(object : DataStore<ProfileRemovalState> {
            override val data = flow {
                if (!readable) throw IOException("read refused")
                emit(ProfileRemovalState())
            }
            override suspend fun updateData(transform: suspend (ProfileRemovalState) -> ProfileRemovalState) =
                error("Read retry cannot mutate recovery state")
        })
        assertEquals(WalletResetRecovery.Unavailable, store.walletResetRecovery.first())
        assertFailsWith<IOException> { store.requireWalletAvailable() }
        readable = true
        store.refreshWalletResetRecovery()
        assertEquals(WalletResetRecovery.Clear, store.walletResetRecovery.first())
    }

    @Test
    fun `a local cleanup that began stays recorded after a real DataStore restart`() = runTest {
        val file = folder.newFile("partial-cleanup").also { it.delete() }
        val firstScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = firstScope) { file })
        val id = UUID.randomUUID().toString()
        try {
            first.withAccess(id, ProfileRemovalScope.WALLET_WIPE) {
                first.begin(id)
                first.beginLocalCleanup()
            }
        } finally {
            requireNotNull(firstScope.coroutineContext[Job]).cancelAndJoin()
        }
        val second =
            ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = backgroundScope) { file })
        assertTrue(second.pendingState().localCleanupStarted)
        second.withAccess(id, ProfileRemovalScope.WALLET_WIPE) { second.complete(id) }
        assertEquals(ProfileRemovalState(), second.pendingState())
    }

    @Test
    fun `observation fails closed with backoff and restarts after explicit durable completion`() = runTest {
        val id = UUID.randomUUID().toString()
        val state = MutableStateFlow(ProfileRemovalState(attemptId = id, scope = ProfileRemovalScope.PROFILE))
        var unavailable = true
        var reads = 0
        val store = ProfileRemovalStore(object : DataStore<ProfileRemovalState> {
            override val data = flow {
                reads++
                if (unavailable) throw IOException("Local storage unavailable")
                emitAll(state)
            }
            override suspend fun updateData(transform: suspend (ProfileRemovalState) -> ProfileRemovalState) =
                transform(state.value).also { state.value = it }
        })
        val observed = mutableListOf<WalletResetRecovery>()
        backgroundScope.launch { store.walletResetRecovery.collect { observed += it } }
        runCurrent()
        advanceTimeBy(1_750)
        runCurrent()
        assertEquals(4, reads)
        assertEquals(WalletResetRecovery.Unavailable, observed.last())
        unavailable = false
        store.withAccess(id) { store.complete(id) }
        runCurrent()
        assertEquals(WalletResetRecovery.Clear, observed.last())
        assertNull(store.pendingAttempt())
    }

    @Test
    fun `observation recovers from prolonged read errors without a cleanup mutation`() = runTest {
        var available = false
        var reads = 0
        val store = ProfileRemovalStore(object : DataStore<ProfileRemovalState> {
            override val data = flow {
                reads++
                if (!available) throw IOException("Local storage unavailable")
                emit(ProfileRemovalState())
            }
            override suspend fun updateData(
                transform: suspend (ProfileRemovalState) -> ProfileRemovalState
            ): ProfileRemovalState =
                error("Read-only recovery must not mutate cleanup state")
        })
        val observed = mutableListOf<WalletResetRecovery>()
        backgroundScope.launch { store.walletResetRecovery.collect { observed += it } }
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(WalletResetRecovery.Unavailable, observed.last())
        available = true
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(WalletResetRecovery.Clear, observed.last())
        assertTrue(reads <= 12, "Local recovery must retain capped backoff")
    }

    @Test
    fun `restart retains pending without authorizing cleanup or another attempt`() = runTest {
        val file = folder.newFile("removal").also { it.delete() }
        val firstScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = firstScope) { file })
        val attempt = UUID.randomUUID().toString()
        try {
            first.withAccess(attempt) { first.begin(attempt) }
        } finally {
            requireNotNull(firstScope.coroutineContext[Job]).cancelAndJoin()
        }
        val second =
            ProfileRemovalStore(DataStoreFactory.create(ProfileRemovalSerializer, scope = backgroundScope) { file })
        assertEquals(attempt, second.pendingAttempt())
        assertFailsWith<ProfileRemovalPending> { second.requireNoPending() }
        assertFailsWith<IllegalStateException> { second.complete(attempt) }
        assertFailsWith<IllegalStateException> { second.withAccess(UUID.randomUUID().toString()) {} }
        second.withAccess(attempt) { second.complete(attempt) }
        assertNull(second.pendingAttempt())
    }

    @Test
    fun `an escaped access context cannot authorize work after its scope finishes`() = runTest {
        val store = ProfileRemovalStore.inMemoryForTesting()
        val id = UUID.randomUUID().toString()
        val stale = store.withAccess(id) {
            store.begin(id)
            currentCoroutineContext().minusKey(Job)
        }
        assertFailsWith<IllegalStateException> { withContext(stale) { store.complete(id) } }
        assertEquals(id, store.pendingAttempt())
    }

    @Test
    fun `a foreign coroutine cannot use a pending owner's access`() = runTest {
        val store = ProfileRemovalStore.inMemoryForTesting()
        val id = UUID.randomUUID().toString()
        store.withAccess(id) {
            store.begin(id)
            val foreign = backgroundScope.async { assertFailsWith<IllegalStateException> { store.complete(id) } }
            foreign.await()
            assertFailsWith<IllegalStateException> { store.complete(UUID.randomUUID().toString()) }
            assertEquals(id, store.pendingAttempt())
        }
    }

    @Test
    fun `malformed persisted marker becomes stable pending recovery across restart`() = runTest {
        val file = folder.newFile("malformed").also { it.writeText("{broken") }
        val firstScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = ProfileRemovalStore(
            DataStoreFactory.create(
                ProfileRemovalSerializer,
                corruptionHandler = profileRemovalCorruptionHandler(),
                scope = firstScope,
            ) { file }
        )
        val recovered = try {
            assertNotNull(first.pendingAttempt()).also {
                assertEquals(WalletResetRecovery.Unreadable(it), first.walletResetRecovery.first())
                assertFailsWith<ProfileRemovalPending> { first.requireWalletAvailable() }
                assertFailsWith<ProfileRemovalPending> { first.requireNoPending() }
                assertFailsWith<IllegalStateException> { first.complete(it) }
            }
        } finally {
            requireNotNull(firstScope.coroutineContext[Job]).cancelAndJoin()
        }
        val second = ProfileRemovalStore(
            DataStoreFactory.create(
                ProfileRemovalSerializer,
                corruptionHandler = profileRemovalCorruptionHandler(),
                scope = backgroundScope,
            ) { file }
        )
        assertEquals(recovered, second.pendingAttempt())
        assertEquals(WalletResetRecovery.Unreadable(recovered), second.walletResetRecovery.first())
        assertFailsWith<ProfileRemovalPending> { second.requireWalletAvailable() }
        assertFailsWith<IllegalStateException> { second.withAccess(recovered) { second.complete(recovered) } }
        second.withAccess(recovered, ProfileRemovalScope.WALLET_WIPE) {
            second.begin(recovered)
            second.complete(recovered)
        }
        assertNull(second.pendingAttempt())
    }

    @Test
    fun `future version with incompatible fields stays intact and cannot be mistaken for corrupt v1`() = runTest {
        for (version in listOf("2", "\"1\"", "null", "1.5")) {
            val bytes = "{\"version\":$version,\"attemptId\":{\"future\":true}}".toByteArray()
            val file = folder.newFile().also { it.writeBytes(bytes) }
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val store = ProfileRemovalStore(
                DataStoreFactory.create(
                    ProfileRemovalSerializer,
                    corruptionHandler = profileRemovalCorruptionHandler(),
                    scope = scope,
                ) { file }
            )
            try {
                val failure = assertFailsWith<IOException> { store.pendingAttempt() }
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }
                        .any { it is UnsupportedProfileRemovalFormat }
                )
                assertTrue(bytes.contentEquals(file.readBytes()))
            } finally {
                requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    @Test
    fun `input read failure is not classified as replaceable corruption`() = runTest {
        val failure = IOException("storage unavailable")
        val stream = object : java.io.InputStream() {
            override fun read(): Int = throw failure
        }
        assertEquals(failure, assertFailsWith<IOException> { ProfileRemovalSerializer.readFrom(stream) })
    }

    @Test
    fun `corrupt recovery state is never interpreted as no pending work`() = runTest {
        for (bytes in listOf(
            "not json".toByteArray(),
            "{\"attemptId\":\"bad\"}".toByteArray(),
            "{\"scope\":\"WALLET_WIPE\"}".toByteArray(),
            "{\"attemptId\":null,\"localCleanupStarted\":true}".toByteArray(),
        )) {
            assertFailsWith<CorruptionException> { ProfileRemovalSerializer.readFrom(ByteArrayInputStream(bytes)) }
        }
        assertFailsWith<CorruptionException> {
            ProfileRemovalSerializer.readFrom(
                ByteArrayInputStream(byteArrayOf(-1))
            )
        }
        assertEquals(ProfileRemovalState(), ProfileRemovalSerializer.readFrom(ByteArrayInputStream("{}".toByteArray())))
    }
}
