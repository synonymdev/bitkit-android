package to.bitkit.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.async.ServiceQueue
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.entities.ConfigEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.models.SettingsBackupV1
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class WalletConnectionRecoveryTest : BaseUnitTest() {
    private val settings = SettingsStore(ApplicationProvider.getApplicationContext<Context>())
    private val keychain = mock<Keychain>()
    private val db = mock<AppDb>()
    private val binding = mock<VssStoreIdProvider>()
    private val vssClients = VssClientCoordinator()
    private val config = MutableStateFlow(listOf(ConfigEntity()))
    private var record: String? = null
    private var pending = false
    private val markers = mutableMapOf<String, String>()
    private lateinit var sut: WalletConnectionRecovery

    @Before
    fun setUp() = runBlocking {
        settings.reset()
        whenever(db.configDao()).thenReturn(mock())
        whenever(db.configDao().getAll()).thenReturn(config)
        whenever(binding.getBackupWalletBinding(any())).thenReturn("original-wallet")
        whenever(keychain.loadString(eq(WalletConnectionRecovery.KEY), any())).thenAnswer { record }
        whenever(keychain.exists(any())).thenAnswer {
            val key = it.getArgument<String>(0)
            (pending && key == Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name) || markers.containsKey(key)
        }
        whenever(keychain.upsertString(any(), any(), eq(0))).thenAnswer {
            val key = it.getArgument<String>(0)
            markers[key] = it.getArgument(1)
            Unit
        }
        whenever(keychain.delete(any(), eq(0))).thenAnswer {
            markers.remove(it.getArgument<String>(0))
            Unit
        }
        whenever(keychain.upsertString(eq(WalletConnectionRecovery.KEY), any(), eq(0))).thenAnswer {
            record = it.getArgument(1)
            Unit
        }
        whenever(keychain.delete(WalletConnectionRecovery.KEY, 0)).thenAnswer { record = null }
        sut = instance()
    }

    @After
    fun tearDown() = runBlocking { settings.reset() }

    private fun instance(store: SettingsStore = settings) = WalletConnectionRecovery(
        keychain,
        db,
        binding,
        store,
        vssClients,
    )

    @Test
    fun `identity change waits for VSS cleanup and keeps admission closed through credentials`() = test {
        val cleanup = CompletableDeferred<Unit>()
        var changed = false
        var drained = false
        val old = launch {
            vssClients.withWallet {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanup.await()
                        drained = true
                    }
                }
            }
        }
        runCurrent()
        val transition = launch {
            sut.withIdentityChange {
                assertTrue(drained)
                assertFailsWith<CancellationException> { vssClients.withWallet {} }
                changed = true
            }
        }
        runCurrent()
        assertFalse(changed)
        cleanup.complete(Unit)
        transition.join()
        assertTrue(changed)
        old.join()
        vssClients.withWallet {}
    }

    @Test
    fun `receipt checks derive the wallet binding only once per admitted operation`() = test {
        var derivations = 0
        whenever(binding.getBackupWalletBinding(0)).thenAnswer {
            derivations += 1
            "original-wallet"
        }
        repeat(2) { operation ->
            sut.withReceiptOperation { receipt ->
                repeat(200) { receipt.requireCurrent() }
                receipt.commitReceiptState { assertEquals(operation + 1, derivations) }
            }
        }
    }

    @Test
    fun `receipt admission rejects unavailable wallet credentials before entering Core work`() = test {
        whenever(binding.getBackupWalletBinding(0)).thenAnswer { throw AppError("binding unavailable") }
        var entered = false
        assertFailsWith<AppError> { sut.withReceiptOperation { entered = true } }
        assertFalse(entered)
    }

    @Test
    fun `receipt work can complete while restoration holds the ordinary operation lock`() = test {
        sut.withOperation(sut.captureOwner()) {
            sut.withReceiptOperation { receipt ->
                receipt.requireCurrent()
                assertEquals("committed", receipt.commitReceiptState { "committed" })
            }
        }
    }

    @Test
    fun `receipt scope rejects escaped writes and recursive replacement`() = test {
        lateinit var escaped: WalletConnectionRecovery.Session
        sut.withReceiptOperation {
            escaped = it
            assertFailsWith<IllegalStateException> { sut.withIdentityChange { error("must not replace") } }
        }
        assertFailsWith<CancellationException> { escaped.commitReceiptState { error("must not write") } }
    }

    @Test
    fun `cancelled original receipt cannot write through the Core replacement job`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempted = CompletableDeferred<Boolean>()
        var committed = false
        val operation = launch {
            sut.withReceiptOperation { receipt ->
                ServiceQueue.CORE.background {
                    entered.complete(Unit)
                    release.await()
                    val failure = runCatching { receipt.commitReceiptState { committed = true } }.exceptionOrNull()
                    attempted.complete(failure is CancellationException)
                }
            }
        }
        entered.await()
        operation.cancel()
        runCurrent()
        assertFalse(operation.isCompleted, "Admission must outlive the Core worker")
        release.complete(Unit)
        assertTrue(attempted.await())
        operation.join()
        assertFalse(committed)
    }

    @Test
    fun `same seed replacement drains the actual Core receipt before any credential cleanup`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempted = CompletableDeferred<Boolean>()
        var committed = false
        val operation = launch {
            sut.withReceiptOperation { receipt ->
                ServiceQueue.CORE.background {
                    entered.complete(Unit)
                    release.await()
                    val failure = runCatching { receipt.commitReceiptState { committed = true } }.exceptionOrNull()
                    attempted.complete(failure is CancellationException)
                }
            }
        }
        entered.await()
        var replaced = false
        val replacement = launch { sut.withIdentityChange { replaced = true } }
        runCurrent()
        assertFalse(replaced)
        assertFalse(operation.isCompleted)
        release.complete(Unit)
        assertTrue(attempted.await())
        operation.join()
        replacement.join()
        assertTrue(replaced)
        assertFalse(committed)
        sut.withReceiptOperation { it.commitReceiptState { committed = true } }
        assertTrue(committed)
    }

    @Test
    fun `queued wallet generation is revoked during same seed replacement`() = test {
        val original = sut.currentGeneration()
        assertTrue(sut.isCurrentGeneration(original))

        sut.withIdentityChange {
            assertFalse(sut.isCurrentGeneration(original))
            assertNull(sut.currentGeneration())
        }

        assertFalse(sut.isCurrentGeneration(original))
        assertTrue(sut.isCurrentGeneration(sut.currentGeneration()))
    }

    @Test
    fun `new instance preserves selected fields through remote restore without changing unrelated settings`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        val restarted = instance()
        restarted.withOperation(restarted.captureOwner()) { session ->
            val remote = SettingsData(electrumServer = "ssl://old.example:50002", selectedCurrency = "EUR")
            session.restoreSettings(SettingsBackupV1(createdAt = 0, settings = remote))
            session.replay()
            assertEquals("ssl://chosen.example:50002", settings.data.first().electrumServer)
            assertEquals("EUR", settings.data.first().selectedCurrency)
            session.complete()
        }
        assertNull(record)
    }

    @Test
    fun `record holding a retired default server replays and completes as the current default`() = test {
        val retired = "ssl://fulcrum.bitkit.blocktank.to:8900"
        sut.withOperation(sut.captureOwner()) { it.save(electrum = retired) }
        assertTrue(record.orEmpty().contains(retired))

        val restarted = instance()
        restarted.withOperation(restarted.captureOwner()) { session ->
            session.replay()
            assertEquals(Env.electrumServerUrl, settings.data.first().electrumServer)
            session.complete()
        }
        assertNull(record)
    }

    @Test
    fun `a record of an earlier version applies its server and leaves the RGS server alone`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "tcp://chosen.example:50001") }
        record = record.orEmpty().removeSuffix("}") + ""","rgs":{"value":null}}"""
        settings.update { SettingsData(rgsServerUrl = "https://rgs.example") }

        val restarted = instance()
        restarted.withOperation(restarted.captureOwner()) { it.replay() }

        val restored = settings.data.first()
        assertEquals("tcp://chosen.example:50001", restored.electrumServer)
        assertEquals("https://rgs.example", restored.rgsServerUrl)
    }

    @Test
    fun `pending wallet restore retains the correction after the wallet started`() = test {
        pending = true
        sut.withOperation(sut.captureOwner()) { session ->
            session.save(electrum = Env.electrumServerUrl)
            session.replay()
            session.complete()
        }
        assertNotNull(record)
    }

    @Test
    fun `a correction the settings do not hold yet stays`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        settings.update { it.copy(electrumServer = Env.electrumServerUrl) }

        sut.withOperation(sut.captureOwner()) { it.complete() }
        assertNotNull(record)

        sut.withOperation(sut.captureOwner()) { session ->
            session.replay()
            session.complete()
        }
        assertNull(record)
        assertEquals("ssl://chosen.example:50002", settings.data.first().electrumServer)
    }

    @Test
    fun `a forgotten correction is not applied again`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        sut.withOperation(sut.captureRuntimeOwner()) { it.forget() }
        settings.update { it.copy(electrumServer = "ssl://later.example:50002") }

        val restarted = instance()
        restarted.withOperation(restarted.captureOwner()) { it.replay() }

        assertNull(record)
        assertEquals("ssl://later.example:50002", settings.data.first().electrumServer)
    }

    @Test
    fun `a later choice also removes a record this version cannot read`() = test {
        for (value in listOf("not-json", """{"version":99}""")) {
            record = value
            sut.withOperation(sut.captureRuntimeOwner()) { it.forget() }
            assertNull(record)
        }
    }

    @Test
    fun `a later choice keeps the record while a restore is owed`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }

        pending = true
        sut.withOperation(sut.captureRuntimeOwner()) { it.forget() }
        assertNotNull(record)

        whenever(keychain.exists(any())).thenAnswer { throw AppError("keychain unavailable") }
        assertFailsWith<AppError> { sut.withOperation(sut.captureRuntimeOwner()) { it.forget() } }
        assertNotNull(record)
    }

    @Test
    fun `settings failure retains durable choice for restart replay`() = test {
        val unavailable = mock<SettingsStore>()
        whenever(unavailable.update(any())).thenAnswer { throw AppError("settings unavailable") }
        val failed = instance(unavailable)
        assertFailsWith<AppError> {
            failed.withOperation(failed.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        }
        assertNotNull(record)
        val restarted = instance()
        restarted.withOperation(restarted.captureOwner()) { it.replay() }
        assertEquals("ssl://chosen.example:50002", settings.data.first().electrumServer)
    }

    @Test
    fun `unacknowledged intent write never changes settings`() = test {
        whenever(keychain.upsertString(eq(WalletConnectionRecovery.KEY), any(), eq(0)))
            .thenAnswer { throw AppError("keychain unavailable") }
        val before = settings.data.first()
        assertFailsWith<AppError> {
            sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        }
        assertNull(record)
        assertEquals(before, settings.data.first())
    }

    @Test
    fun `corrupt or future record fails closed without replacing its bytes`() = test {
        for (value in listOf("not-json", """{"version":99}""")) {
            record = value
            assertFailsWith<IllegalArgumentException> {
                sut.withOperation(sut.captureOwner()) { it.save(electrum = Env.electrumServerUrl) }
            }
            assertEquals(value, record)
        }
    }

    @Test
    fun `unavailable record is not treated as an absent override`() = test {
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenAnswer { throw AppError("read failed") }
        assertFailsWith<AppError> { sut.withOperation(sut.captureOwner()) { it.replay() } }
    }

    @Test
    fun `wallet replacement after confirmation cannot save to new identity`() = test {
        val owner = sut.captureOwner()
        whenever(binding.getBackupWalletBinding(0)).thenReturn("replacement-wallet")
        assertFailsWith<ConnectionRecoveryOwnerChanged> {
            sut.withOperation(owner) { it.save(electrum = Env.electrumServerUrl) }
        }
        assertNull(record)
    }

    @Test
    fun `active index replacement cannot reuse old confirmation`() = test {
        val owner = sut.captureOwner()
        config.value = listOf(ConfigEntity(1))
        assertFailsWith<ConnectionRecoveryOwnerChanged> { sut.withOperation(owner) { it.replay() } }
    }

    @Test
    fun `same seed replacement revokes earlier owner and escaped session`() = test {
        val owner = sut.captureOwner()
        lateinit var ended: WalletConnectionRecovery.Session
        sut.withOperation(owner) { ended = it }
        assertFailsWith<IllegalStateException> { ended.replay() }
        sut.withIdentityChange { }
        assertFailsWith<CancellationException> { sut.withOperation(owner) { it.replay() } }
        sut.withOperation(sut.captureOwner()) { it.save(electrum = Env.electrumServerUrl) }
        assertNotNull(record)
    }

    @Test
    fun `cancellation during validation does not persist a choice`() = test {
        val entered = CompletableDeferred<Unit>()
        val validation = CompletableDeferred<Unit>()
        val operation = launch {
            sut.withOperation(sut.captureOwner()) { session ->
                entered.complete(Unit)
                validation.await()
                session.save(electrum = Env.electrumServerUrl)
            }
        }
        entered.await()
        operation.cancel()
        operation.join()
        assertNull(record)
    }

    @Test
    fun `view cancellation after durable write starts still commits normal settings`() = test {
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(eq(WalletConnectionRecovery.KEY), any(), eq(0))).doSuspendableAnswer {
            record = it.getArgument(1)
            writing.complete(Unit)
            release.await()
        }
        val operation = launch {
            sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://chosen.example:50002") }
        }
        writing.await()
        operation.cancel()
        release.complete(Unit)
        operation.join()
        assertEquals("ssl://chosen.example:50002", settings.data.first().electrumServer)
        assertNotNull(record)
    }

    @Test
    fun `wipe drains noncancellable intent before erasing and rejects queued old owners`() = test {
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val owner = sut.captureOwner()
        whenever(keychain.upsertString(eq(WalletConnectionRecovery.KEY), any(), eq(0))).doSuspendableAnswer {
            record = it.getArgument(1)
            writing.complete(Unit)
            release.await()
        }
        val first = launch { sut.withOperation(owner) { it.save(electrum = Env.electrumServerUrl) } }
        writing.await()
        var secondRan = false
        val second = launch { sut.withOperation(owner) { secondRan = true } }
        runCurrent()
        var wiped = false
        val wipe = async {
            sut.withIdentityChange {
                record = null
                wiped = true
            }
        }
        runCurrent()
        assertFalse(wiped)
        release.complete(Unit)
        first.join()
        second.join()
        wipe.await()
        assertTrue(wiped)
        assertFalse(secondRan)
        assertNull(record)
    }

    @Test
    fun `canceled identity change releases admission after draining the old writer`() = test {
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(eq(WalletConnectionRecovery.KEY), any(), eq(0))).doSuspendableAnswer {
            record = it.getArgument(1)
            writing.complete(Unit)
            release.await()
        }
        val writer = launch {
            sut.withOperation(sut.captureOwner()) { it.save(electrum = Env.electrumServerUrl) }
        }
        writing.await()
        var replacementRan = false
        val replacement = launch { sut.withIdentityChange { replacementRan = true } }
        runCurrent()
        replacement.cancel()
        release.complete(Unit)
        writer.join()
        replacement.join()
        assertFalse(replacementRan)
        assertTrue(runCatching { sut.captureOwner() }.isSuccess)
    }

    @Test
    fun `the start of the wallet does not wait for another operation`() = test {
        val entered = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val owner = sut.captureOwner()
        val operation = launch {
            sut.withOperation(owner) {
                entered.complete(Unit)
                started.await()
            }
        }
        entered.await()
        sut.withStartup(owner) { started.complete(Unit) }
        operation.join()
    }

    @Test
    fun `whoever waits for an identity change goes on once it ended`() = test {
        val release = CompletableDeferred<Unit>()
        val change = launch { sut.withIdentityChange { release.await() } }
        runCurrent()
        val waiting = launch { sut.awaitIdentityChange() }
        runCurrent()
        assertFalse(waiting.isCompleted)

        release.complete(Unit)
        change.join()
        waiting.join()
    }

    @Test
    fun `older startup replay cannot overwrite a newly acknowledged save`() = test {
        val state = MutableStateFlow(SettingsData())
        val store = mock<SettingsStore>()
        whenever(store.data).thenReturn(state)
        var pauseReplay = false
        val replayWriting = CompletableDeferred<Unit>()
        val releaseReplay = CompletableDeferred<Unit>()
        whenever(store.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            if (pauseReplay) {
                pauseReplay = false
                replayWriting.complete(Unit)
                releaseReplay.await()
            }
            state.value = transform(state.value)
        }
        val coordinator = instance(store)
        val owner = coordinator.captureOwner()
        coordinator.withOperation(owner) { it.save(electrum = "ssl://first.example:50002") }
        pauseReplay = true
        val replay = launch { coordinator.withStartup(owner) { it.replay() } }
        replayWriting.await()
        var saved = false
        val save = launch {
            coordinator.withOperation(owner) { it.save(electrum = "ssl://second.example:50002") }
            saved = true
        }
        runCurrent()
        assertFalse(saved)
        releaseReplay.complete(Unit)
        replay.join()
        save.join()
        assertTrue(saved)
        assertEquals("ssl://second.example:50002", state.value.electrumServer)
    }

    @Test
    fun `ordinary admission without corrections does not derive backup credentials`() = test {
        whenever(binding.getBackupWalletBinding(0)).thenAnswer { throw AppError("binding unavailable") }
        val before = settings.data.first()
        sut.withCurrentWallet { it.replay() }
        sut.withStartup(sut.captureRuntimeOwner()) { it.replay() }
        assertEquals(before, settings.data.first())
    }

    @Test
    fun `runtime admission still validates persisted correction credentials`() = test {
        sut.withOperation(sut.captureOwner()) { it.save(electrum = "ssl://corrected.example:50002") }
        whenever(binding.getBackupWalletBinding(0)).thenAnswer { throw AppError("binding unavailable") }
        assertFailsWith<AppError> { sut.withCurrentWallet { it.replay() } }
        assertTrue(record != null)
    }

    @Test
    fun `capture requested during replacement never adopts its new lifecycle`() = test {
        val replacing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val replacement = launch {
            sut.withIdentityChange {
                replacing.complete(Unit)
                release.await()
            }
        }
        replacing.await()
        val capture = async { runCatching { sut.captureOwner() } }
        runCurrent()
        val rejectedWithoutWaiting = capture.isCompleted
        release.complete(Unit)
        replacement.join()
        val result = capture.await()
        assertTrue(rejectedWithoutWaiting)
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `cancellation during local drain preserves native owner and skips identity change`() = test {
        val original = vssClients.owners.value
        val draining = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var replaced = false
        val replacement = launch {
            sut.withIdentityChange(beforeClientsSuspend = {
                withContext(NonCancellable) {
                    draining.complete(Unit)
                    release.await()
                }
            }) { replaced = true }
        }
        draining.await()
        replacement.cancel()
        runCurrent()
        assertFalse(replacement.isCompleted)
        release.complete(Unit)
        replacement.join()
        assertFalse(replaced)
        assertEquals(original, vssClients.owners.value)
        vssClients.withWallet { }
    }

    @Test
    fun `rejected conditional migration preserves the current wallet admission`() = test {
        val owner = sut.captureOwner()
        assertFailsWith<CancellationException> {
            sut.withIdentityChange<Unit>(isStillNeeded = { false }) { error("stale migration must not run") }
        }
        sut.withOperation(owner) { it.replay() }
    }

    @Test
    fun `a wipe ends the change that runs and takes its turn, without ending the caller of the change`() = test {
        val steps = mutableListOf<String>()
        val restore = launch {
            assertFailsWith<CancellationException> {
                sut.withIdentityChange {
                    try {
                        awaitCancellation()
                    } finally {
                        steps += "restore ended"
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            steps += "caller goes on"
        }
        runCurrent()

        sut.takeOverIdentity(30.seconds) { steps += "wiped" }
        restore.join()

        assertTrue(steps.indexOf("restore ended") < steps.indexOf("wiped"), "$steps")
        assertTrue("caller goes on" in steps)
        assertFalse(restore.isCancelled)
        sut.withIdentityChange { steps += "next" }
        assertEquals("next", steps.last())
    }

    @Test
    fun `a change that queued behind the one a wipe ends does not start before the wipe`() = test {
        val steps = mutableListOf<String>()
        val first = launch { runCatching { sut.withIdentityChange(isStillNeeded = { awaitCancellation() }) { } } }
        val second = launch { runCatching { sut.withIdentityChange { awaitCancellation() } } }
        runCurrent()

        sut.takeOverIdentity(30.seconds) { steps += "wiped" }
        first.join()
        second.join()

        assertEquals(listOf("wiped"), steps)
        sut.withIdentityChange { steps += "next" }
        assertEquals("next", steps.last())
    }

    @Test
    fun `a wipe also ends a change that still looks whether it is needed`() = test {
        val steps = mutableListOf<String>()
        val restore = launch {
            runCatching {
                sut.withIdentityChange(isStillNeeded = { awaitCancellation() }) { steps += "restored" }
            }
            steps += "restore ended"
        }
        runCurrent()

        sut.takeOverIdentity(30.seconds) { steps += "wiped" }
        restore.join()

        assertEquals(setOf("restore ended", "wiped"), steps.toSet())
        sut.withIdentityChange { steps += "next" }
        assertEquals("next", steps.last())
    }

    @Test
    fun `a wipe that cannot end a change or an operation in 30 seconds fails and touches nothing`() = test {
        val owner = sut.captureOwner()
        val stuck = listOf<suspend (suspend () -> Unit) -> Unit>(
            { block -> sut.withIdentityChange { block() } },
            { block -> sut.withOperation(owner) { block() } },
        )
        stuck.reversed().forEach { run ->
            val release = CompletableDeferred<Unit>()
            val change = launch { runCatching { run { withContext(NonCancellable) { release.await() } } } }
            runCurrent()
            var hasWiped = false
            try {
                val wipe = async { runCatching { sut.takeOverIdentity(30.seconds) { hasWiped = true } } }
                advanceTimeBy(29.seconds)
                assertFalse(wipe.isCompleted)
                advanceTimeBy(2.seconds)

                assertTrue(wipe.isCompleted)
                assertIs<WalletChangeStillRunning>(wipe.await().exceptionOrNull())
                assertFalse(hasWiped)
            } finally {
                // Also after a failed check, or the test would wait for the change without an end
                release.complete(Unit)
            }

            // The next try has its turn once the other ended
            change.join()
            sut.takeOverIdentity(30.seconds) { hasWiped = true }
            assertTrue(hasWiped)
        }
    }
}
