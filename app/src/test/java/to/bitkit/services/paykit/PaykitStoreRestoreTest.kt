package to.bitkit.services.paykit

import com.synonym.paykit.AccountEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.di.json
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PaykitStoreRestoreTest : BaseUnitTest() {
    companion object {
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private val IDENTITY_BYTES = checkNotNull(PubkyPublicKeyFormat.toBytes(IDENTITY))
        private val OTHER_IDENTITY = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 1 }))
        private val APP_ID = ByteArray(16) { 7 }
        private val SIGNER_ID = byteArrayOf(1)
        private val COPY = PaykitStoreCopy(APP_ID, 1uL, 2uL, byteArrayOf(5))
    }

    private val steps = FakeSteps()
    private val stateStore = MemoryStateStore()
    private var backup: PaykitStoreCopy? = COPY
    private var loadError: Exception? = null
    private val asked = mutableListOf<ByteArray>()
    private val markersAtDeletion = mutableListOf<PaykitEnrollmentState?>()
    private val sut = PaykitStoreRestore(
        steps = steps,
        stateStore = stateStore,
        deleteStore = { markersAtDeletion += it.takeIf { stateStore.state === it } },
        load = { identity ->
            asked += identity
            loadError?.let { throw it }
            backup
        },
        signerId = { SIGNER_ID },
    )

    @Test
    fun `a backed up app opens with its own app id instead of a new enrollment`() = test {
        assertEquals("wallet", sut.restore(IDENTITY))

        assertContentEquals(IDENTITY_BYTES, asked.single())
        assertEquals(listOf(COPY), steps.restored)
        val saved = assertNotNull(stateStore.state)
        assertEquals(APP_ID.toHex(), saved.appId)
        assertEquals(PaykitEnrollmentState.SCOPES, saved.scopes)
        assertTrue(saved.isFor(IDENTITY) && saved.isRestoredUnread)
        assertEquals(SIGNER_ID.toHex(), saved.missingSignerId)
        // Killed right after: the next start opens this app, and doesn't restore the same bytes over it.
        assertEquals(0, steps.reads)
    }

    @Test
    fun `without a backup the identity enrolls`() = test {
        backup = null

        assertNull(sut.restore(IDENTITY))

        assertEquals(1, asked.size)
        assertTrue(steps.restored.isEmpty())
        assertNull(stateStore.state)
    }

    @Test
    fun `with a backup paykit can't use the identity enrolls`() = test {
        val unusable = listOf(
            WalletException.NeedsUser(failure("backup_unusable")),
            WalletException.InvalidInput("backup"),
            WalletException.Recovery(failure("backup_naming_key")),
            WalletException.NotSent(failure("client_usage")),
        )
        for (error in unusable) {
            steps.restored.clear()
            steps.restoreError = error

            assertNull(sut.restore(IDENTITY), "$error")

            assertEquals(1, steps.restored.size, "$error")
            assertNull(stateStore.state)
        }
    }

    @Test
    fun `while the backup can't be reached the wallet stays closed and nothing enrolls`() = test {
        loadError = AppError("offline")

        assertFailsWith<AppError> { sut.restore(IDENTITY) }

        assertNull(stateStore.state)
        loadError = null
        assertEquals("wallet", sut.restore(IDENTITY))
    }

    @Test
    fun `a restore cut short is made again with the same backup, never answered by an enrollment`() = test {
        val errors = listOf(
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.RetryLater(failure("not_now")),
            WalletException.OutcomeUnknown(failure("transport")),
            WalletException.NeedsUser(failure("backup_outdated")),
        )
        for (error in errors) {
            steps.restoreError = error
            assertEquals<Any?>(
                error::class,
                runCatching { sut.restore(IDENTITY) }.exceptionOrNull()?.let { it::class },
            )
            assertNull(stateStore.state)
        }
        steps.restoreError = null

        assertEquals("wallet", sut.restore(IDENTITY))
        assertTrue(steps.restored.all { it === COPY })
    }

    @Test
    fun `a restored wallet that can't be marked is closed, not left open`() = test {
        stateStore.saveError = AppError("keychain")
        assertFailsWith<AppError> { sut.restore(IDENTITY) }
        assertEquals(listOf("wallet"), steps.closed)
    }

    @Test
    fun `an app taken back opens from the other phone's backup over the store it has here`() = test {
        val state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID).withRingSession("ring")
        stateStore.state = state
        var marked: PaykitEnrollmentState? = null
        steps.onRestore = { marked = stateStore.state }

        assertEquals("wallet", sut.takeBack(state, PaykitTakenBack(IDENTITY, COPY)))

        assertEquals(listOf(COPY), steps.restored)
        val saved = assertNotNull(stateStore.state)
        assertEquals(state.reference, saved.reference)
        assertEquals(APP_ID.toHex(), saved.appId)
        assertEquals("ring", saved.ringSessionOf(IDENTITY))
        // As after any restore: whether the app is still there is read first, and its signer is on the other phone.
        assertTrue(saved.isRestoredUnread)
        assertEquals(SIGNER_ID.toHex(), saved.missingSignerId)
        // Before the restore, so a kill right after it forgets neither.
        assertSame(saved, marked)
        assertTrue(markersAtDeletion.isEmpty())
    }

    @Test
    fun `the backup of another identity or app is never taken over the store here`() = test {
        val copy = PaykitStoreCopy(ByteArray(16) { 8 }, 1uL, 2uL, byteArrayOf(5))
        val state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)
        stateStore.state = state

        for (back in listOf(PaykitTakenBack(OTHER_IDENTITY, COPY), PaykitTakenBack(IDENTITY, copy))) {
            assertNull(sut.takeBack(state, back))
        }

        assertTrue(steps.restored.isEmpty())
        assertSame(state, stateStore.state)
    }

    @Test
    fun `an app that can't be taken back keeps its store and its marker, whatever stopped it`() = test {
        val state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)
        stateStore.state = state
        val errors = listOf(
            WalletException.NeedsUser(failure("backup_unusable")),
            WalletException.RetryLater(failure("not_now")),
        )
        for (error in errors) {
            steps.restoreError = error

            assertFailsWith<WalletException> { sut.takeBack(state, PaykitTakenBack(IDENTITY, COPY)) }

            assertEquals(json.encodeToString(state), json.encodeToString(stateStore.state))
        }
        steps.restoreError = null
        lateinit var takingBack: Job
        steps.onRestore = { takingBack.cancel() }
        takingBack = launch(start = CoroutineStart.LAZY) { sut.takeBack(state, PaykitTakenBack(IDENTITY, COPY)) }
        takingBack.join()
        assertEquals(json.encodeToString(state), json.encodeToString(stateStore.state))
        assertEquals(3, steps.restored.size)
        assertTrue(markersAtDeletion.isEmpty())
    }

    @Test
    fun `a restored app is read once, and then opens as any other`() = test {
        sut.restore(IDENTITY)

        assertTrue(sut.isStillInstalled("wallet"))
        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(1, steps.reads)
        val saved = assertNotNull(stateStore.state)
        assertFalse(saved.isRestoredUnread)
        assertEquals(SIGNER_ID.toHex(), saved.missingSignerId)
        assertTrue(steps.closed.isEmpty())
    }

    @Test
    fun `what changes while a restored app is read, or can't be taken back, is kept`() = test {
        val state = PaykitEnrollmentState.fresh(IDENTITY).restored(APP_ID, SIGNER_ID).withRingSession("ring")
        stateStore.state = state
        steps.onRead = { stateStore.state = stateStore.state?.withoutRingSession() }

        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(false, stateStore.state?.isRestoredUnread)
        assertNull(stateStore.state?.ringSession)

        val taken = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID).withRingSession("ring")
        stateStore.state = taken
        steps.onRestore = { stateStore.state = stateStore.state?.withoutRingSession() }
        steps.restoreError = WalletException.RetryLater(failure("not_now"))

        assertFailsWith<WalletException> { sut.takeBack(taken, PaykitTakenBack(IDENTITY, COPY)) }

        val left = assertNotNull(stateStore.state)
        assertNull(left.ringSession)
        // As it was before in all else.
        assertFalse(left.isRestoredUnread)
        assertNull(left.missingSignerId)
        assertTrue(left.isEnrolledUnread)
    }

    @Test
    fun `a restored app that was removed is closed and its store deleted, so the identity enrolls`() = test {
        sut.restore(IDENTITY)
        steps.isRemoved = true

        assertFalse(sut.isStillInstalled("wallet"))

        assertEquals(listOf("wallet"), steps.closed)
        // Its records are kept for their identity first, which the marker names.
        assertEquals(APP_ID.toHex(), markersAtDeletion.single()?.appId)
        assertNull(stateStore.state)
    }

    @Test
    fun `that the session was refused outlives a restored app that was removed`() = test {
        sut.restore(IDENTITY)
        steps.isRemoved = true
        // It is found while the app is read.
        steps.onRead = { stateStore.state = stateStore.state?.sessionRefused() }

        assertFalse(sut.isStillInstalled("wallet"))

        val left = checkNotNull(stateStore.state)
        assertTrue(left.isFirst && left.isSessionRefused && left.isSignedElsewhere)
        assertFalse(left.isRestoredUnread)
        assertEquals(1, markersAtDeletion.size)
    }

    @Test
    fun `a first read that fails leaves the restored wallet open, and the next open makes it again`() = test {
        sut.restore(IDENTITY)
        steps.readError = WalletException.RetryLater(failure("offline"))

        assertTrue(sut.isStillInstalled("wallet"))
        assertTrue(steps.closed.isEmpty() && markersAtDeletion.isEmpty())
        assertEquals(true, stateStore.state?.isRestoredUnread)

        steps.readError = null
        steps.isRemoved = true
        assertFalse(sut.isStillInstalled("wallet"))
        assertEquals(2, steps.reads)
    }

    @Test
    fun `the app of a deleted profile, restored from a backup that stayed, is dropped once its leave shows`() = test {
        sut.restore(IDENTITY)
        // Until the identity's signer ran again, Paykit only knows that the app isn't current.
        steps.readError = WalletException.Recovery(failure("dispatch_not_current"))
        assertTrue(sut.isStillInstalled("wallet"))
        assertEquals(true, stateStore.state?.isRestoredUnread)

        steps.readError = null
        steps.isRemoved = true
        assertFalse(sut.isStillInstalled("wallet"))
        assertNull(stateStore.state)
    }

    @Test
    fun `a first read with more to come leaves the restored wallet open and is made again at the next open`() = test {
        sut.restore(IDENTITY)
        steps.isRemoved = null

        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(true, stateStore.state?.isRestoredUnread)
    }

    @Test
    fun `a wallet whose enrollment can't be read once it opened is closed, not left open`() = test {
        sut.restore(IDENTITY)
        stateStore.loadError = AppError("keychain")

        assertFailsWith<AppError> { sut.isStillInstalled("wallet") }

        assertEquals(listOf("wallet"), steps.closed)
    }

    @Test
    fun `an app that was enrolled here is opened without a read of its own`() = test {
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)

        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(0, steps.reads)
    }

    @Test
    fun `a start cancelled during the first read closes the restored wallet`() = test {
        sut.restore(IDENTITY)
        val reading = CompletableDeferred<Unit>()
        steps.onRead = {
            reading.complete(Unit)
            CompletableDeferred<Unit>().await()
        }

        val opening = launch { sut.isStillInstalled("wallet") }
        reading.await()
        opening.cancelAndJoin()

        assertEquals(listOf("wallet"), steps.closed)
        assertEquals(true, stateStore.state?.isRestoredUnread)
    }

    @Test
    fun `an app is gone when it left or paykit refuses it as removed, not when the feed or account stops`() = test {
        val events = listOf(
            AccountEvent.Removed to false,
            AccountEvent.Left to true,
            AccountEvent.AccountGone to false,
            AccountEvent.AccountBack to false,
        )
        for ((event, isRemoved) in events) {
            val wallet = mock<NativeWallet>()
            val report = mock<WalletReceiveReport> {
                on { this.events } doReturn
                    listOf(WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Account(event)))
            }
            whenever(wallet.receive()).thenReturn(report)
            assertEquals(isRemoved, wallet.isAppRemoved { _, _ -> }, "$event")
            whenever(report.more).thenReturn(true)
            assertEquals(isRemoved.takeIf { it }, wallet.isAppRemoved { _, _ -> }, "$event, with more to come")
        }

        val refusals = listOf(
            WalletException.Recovery(failure("left")),
            WalletException.NeedsUser(failure("app_removed")),
        )
        for (refusal in refusals) {
            val wallet = mock<NativeWallet>()
            whenever(wallet.receive()).thenAnswer { throw refusal }
            assertEquals(true, wallet.isAppRemoved { _, _ -> }, "$refusal")
        }

        for (code in listOf("gone", "dispatch_not_current")) {
            val wallet = mock<NativeWallet>()
            whenever(wallet.receive()).thenAnswer { throw WalletException.Recovery(failure(code)) }
            assertFailsWith<WalletException.Recovery>(code) { wallet.isAppRemoved { _, _ -> } }
        }
    }

    @Test
    fun `a restored app that was removed is dropped however its first read went`() = test {
        val more = mock<WalletReceiveReport> {
            on { events } doReturn emptyList()
            on { more } doReturn true
        }
        // Each with the times it happens before Paykit tells of the removal.
        val firstReads = mapOf<String, Pair<Int, () -> WalletReceiveReport>>(
            "The removal comes after more pages than it takes" to Pair(5) { more },
            "It fails" to Pair(1) { throw WalletException.RetryLater(failure("offline")) },
        )
        val failures = mutableListOf<Throwable>()
        for ((case, firstRead) in firstReads) {
            val (times, read) = firstRead
            failures.clear()
            val wallet = mock<NativeWallet>()
            val host = mock<WalletHost>()
            whenever(host.restore(APP_ID, COPY.data)).thenReturn(wallet)
            val restore = PaykitStoreRestore(
                steps = PaykitSdkStoreRestoreSteps(
                    host,
                    mayRead = { true },
                    onFailed = { failures += it },
                    onRestored = {},
                    onRead = { _, _ -> },
                ),
                stateStore = stateStore,
                deleteStore = { markersAtDeletion += it.takeIf { stateStore.state === it } },
                load = { COPY },
                signerId = { null },
            )
            var reads = 0
            whenever(wallet.receive()).thenAnswer {
                if (reads++ < times) read() else throw WalletException.NeedsUser(failure("app_removed"))
            }

            assertTrue(restore.isStillInstalled(checkNotNull(restore.restore(IDENTITY))), case)
            assertEquals(true, stateStore.state?.isRestoredUnread, case)
            assertEquals(if (case == "It fails") 1 else 0, failures.size, case)

            assertFalse(restore.isStillInstalled(wallet), case)
            assertNull(stateStore.state, case)
        }
        assertEquals(2, markersAtDeletion.size)
    }

    @Test
    fun `a restored app that opens again is read only once the server may be asked`() = test {
        val wallet = mock<NativeWallet>()
        val host = mock<WalletHost>()
        whenever(host.restore(APP_ID, COPY.data)).thenReturn(wallet)
        whenever(wallet.receive()).thenAnswer { throw WalletException.NeedsUser(failure("app_removed")) }
        var mayRead = false
        val restore = PaykitStoreRestore(
            steps = PaykitSdkStoreRestoreSteps(host, { mayRead }, onFailed = {}, onRestored = {}) { _, _ -> },
            stateStore = stateStore,
            deleteStore = {},
            load = { COPY },
            signerId = { null },
        )

        assertTrue(restore.isStillInstalled(checkNotNull(restore.restore(IDENTITY))))
        assertEquals(true, stateStore.state?.isRestoredUnread)
        verifyBlocking(wallet, never()) { receive() }

        mayRead = true
        assertFalse(restore.isStillInstalled(wallet))
    }

    // What a deleted profile leaves in the wallet backup when its copy there isn't removed.
    @Test
    fun `a restore from the backup of an app that left drops it, so the identity enrolls`() = test {
        val wallet = mock<NativeWallet>()
        val host = mock<WalletHost>()
        whenever(host.restore(APP_ID, COPY.data)).thenReturn(wallet)
        whenever(wallet.receive()).thenAnswer { throw WalletException.Recovery(failure("left")) }
        val restore = PaykitStoreRestore(
            steps = PaykitSdkStoreRestoreSteps(host, { true }, onFailed = {}, onRestored = {}) { _, _ -> },
            stateStore = stateStore,
            deleteStore = { markersAtDeletion += it.takeIf { stateStore.state === it } },
            load = { COPY },
            signerId = { null },
        )

        assertFalse(restore.isStillInstalled(checkNotNull(restore.restore(IDENTITY))))

        verifyBlocking(wallet) { shutdown() }
        assertEquals(APP_ID.toHex(), markersAtDeletion.single()?.appId)
        assertNull(stateStore.state)
    }

    @Test
    fun `the first read after a restore goes on while there is more, over a few pages at most`() = test {
        val more = mock<WalletReceiveReport> {
            on { events } doReturn emptyList()
            on { this.more } doReturn true
        }
        val last = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        val read = mock<NativeWallet>()
        whenever(read.receive()).thenReturn(more, more, last)
        assertEquals(false, read.isAppRemoved { _, _ -> })

        val removed = mock<NativeWallet>()
        whenever(removed.receive()).thenReturn(more, more)
            .thenAnswer { throw WalletException.NeedsUser(failure("app_removed")) }
        assertEquals(true, removed.isAppRemoved { _, _ -> })

        val long = mock<NativeWallet>()
        whenever(long.receive()).thenReturn(more)
        assertNull(long.isAppRemoved { _, _ -> })
        verifyBlocking(long, times(5)) { receive() }
    }

    @Test
    fun `the first read after a restore tells the store's backup where it ended`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        val reads = mutableListOf<WalletReceiveReport>()

        assertEquals(false, wallet.isAppRemoved { _, read -> reads += read })

        assertEquals(listOf(report), reads)
    }

    @Test
    fun `an enrollment saved before restores is one that needs no first read and no signer`() {
        val saved = """{"reference":"aa","clientKey":"bb","authSecret":"cc","appId":"dd"}"""

        val state = json.decodeFromString<PaykitEnrollmentState>(saved)

        assertFalse(state.isRestoredUnread || state.isEnrolledUnread)
        assertNull(state.missingSignerId)
        val restored = state.restored(APP_ID, SIGNER_ID).withRingSession("session")
        assertTrue(restored.isRestoredUnread)
        assertFalse(restored.isEnrolledUnread, "The backup holds whom the user blocked")
        assertEquals(SIGNER_ID.toHex(), restored.missingSignerId)
        assertNull(restored.withSigner().missingSignerId)
    }

    private fun failure(code: String) = mock<WalletFailure> {
        on { code() } doReturn code
        on { context() } doReturn "test"
    }

    private class MemoryStateStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = null
        var saveError: Exception? = null
        var loadError: Exception? = null

        override fun load(): PaykitEnrollmentState? {
            loadError?.let { throw it }
            return state
        }

        override suspend fun save(
            wipesBefore: Int,
            make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
        ): PaykitEnrollmentState? = make(state)?.also {
            currentCoroutineContext().ensureActive()
            saveError?.let { error -> throw error }
            state = it
        }

        override suspend fun delete() {
            state = null
        }
    }

    private class FakeSteps : PaykitStoreRestoreSteps<String> {
        val restored = mutableListOf<PaykitStoreCopy>()
        val closed = mutableListOf<String>()
        var restoreError: WalletException? = null
        var readError: WalletException? = null
        var isRemoved: Boolean? = false
        var reads = 0
        var onRead: suspend () -> Unit = {}
        var onRestore: () -> Unit = {}

        override suspend fun restore(copy: PaykitStoreCopy): String {
            restored += copy
            onRestore()
            currentCoroutineContext().ensureActive()
            restoreError?.let { throw it }
            return "wallet"
        }

        override suspend fun isRemoved(wallet: String): Boolean? {
            reads++
            onRead()
            readError?.let { throw it }
            return isRemoved
        }

        override suspend fun close(wallet: String) {
            closed += wallet
        }
    }
}
