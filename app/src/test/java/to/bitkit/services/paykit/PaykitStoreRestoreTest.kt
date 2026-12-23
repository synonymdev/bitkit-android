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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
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
import kotlin.test.assertTrue

class PaykitStoreRestoreTest : BaseUnitTest() {
    companion object {
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private val IDENTITY_BYTES = checkNotNull(PubkyPublicKeyFormat.toBytes(IDENTITY))
        private val APP_ID = ByteArray(16) { 7 }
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
        deleteStore = { markersAtDeletion += stateStore.state },
        load = { identity ->
            asked += identity
            loadError?.let { throw it }
            backup
        },
    )

    @Test
    fun `a backed up app opens with its own app id instead of a new enrollment`() = test {
        assertEquals("wallet", sut.restore(IDENTITY, isSignerMissing = true))

        assertContentEquals(IDENTITY_BYTES, asked.single())
        assertEquals(listOf(COPY), steps.restored)
        val saved = assertNotNull(stateStore.state)
        assertEquals(APP_ID.toHex(), saved.appId)
        assertEquals(PaykitEnrollmentState.SCOPES, saved.scopes)
        assertTrue(saved.isFor(IDENTITY) && saved.isRestoredUnread && saved.isSignerMissing)
        // Killed right after: the next start opens this app, and doesn't restore the same bytes over it.
        assertEquals(0, steps.reads)
    }

    @Test
    fun `without a backup the identity enrolls`() = test {
        backup = null

        assertNull(sut.restore(IDENTITY, isSignerMissing = true))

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

            assertNull(sut.restore(IDENTITY, isSignerMissing = true), "$error")

            assertEquals(1, steps.restored.size, "$error")
            assertNull(stateStore.state)
        }
    }

    @Test
    fun `while the backup can't be reached the wallet stays closed and nothing enrolls`() = test {
        loadError = AppError("offline")

        assertFailsWith<AppError> { sut.restore(IDENTITY, isSignerMissing = true) }

        assertNull(stateStore.state)
        loadError = null
        assertEquals("wallet", sut.restore(IDENTITY, isSignerMissing = true))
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
                runCatching { sut.restore(IDENTITY, isSignerMissing = true) }.exceptionOrNull()?.let { it::class },
            )
            assertNull(stateStore.state)
        }
        steps.restoreError = null

        assertEquals("wallet", sut.restore(IDENTITY, isSignerMissing = true))
        assertTrue(steps.restored.all { it === COPY })
    }

    @Test
    fun `a restored wallet that can't be marked is closed, not left open`() = test {
        stateStore.saveError = AppError("keychain")
        assertFailsWith<AppError> { sut.restore(IDENTITY, isSignerMissing = true) }
        assertEquals(listOf("wallet"), steps.closed)
    }

    @Test
    fun `a restored app is read once, and then opens as any other`() = test {
        sut.restore(IDENTITY, isSignerMissing = true)

        assertTrue(sut.isStillInstalled("wallet"))
        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(1, steps.reads)
        val saved = assertNotNull(stateStore.state)
        assertFalse(saved.isRestoredUnread)
        assertTrue(saved.isSignerMissing)
        assertTrue(steps.closed.isEmpty())
    }

    @Test
    fun `a restored app that was removed is closed and its store deleted, so the identity enrolls`() = test {
        sut.restore(IDENTITY, isSignerMissing = true)
        steps.isRemoved = true

        assertFalse(sut.isStillInstalled("wallet"))

        assertEquals(listOf("wallet"), steps.closed)
        // Its records are kept for their identity first, which the marker names.
        assertEquals(APP_ID.toHex(), markersAtDeletion.single()?.appId)
        assertNull(stateStore.state)
    }

    @Test
    fun `a first read that fails leaves the restored wallet open, and the next open makes it again`() = test {
        sut.restore(IDENTITY, isSignerMissing = false)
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
        sut.restore(IDENTITY, isSignerMissing = true)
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
        sut.restore(IDENTITY, isSignerMissing = false)
        steps.isRemoved = null

        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(true, stateStore.state?.isRestoredUnread)
    }

    @Test
    fun `an app that was enrolled here is opened without a read of its own`() = test {
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)

        assertTrue(sut.isStillInstalled("wallet"))

        assertEquals(0, steps.reads)
    }

    @Test
    fun `a start cancelled during the first read closes the restored wallet`() = test {
        sut.restore(IDENTITY, isSignerMissing = true)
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
        val firstReads = mapOf<String, () -> WalletReceiveReport>(
            "The removal comes after more pages than it takes" to { more },
            "It fails" to { throw WalletException.RetryLater(failure("offline")) },
        )
        for ((case, firstRead) in firstReads) {
            val wallet = mock<NativeWallet>()
            val host = mock<WalletHost>()
            whenever(host.restore(APP_ID, COPY.data)).thenReturn(wallet)
            val restore = PaykitStoreRestore(
                steps = PaykitSdkStoreRestoreSteps(host) { _, _ -> },
                stateStore = stateStore,
                deleteStore = { markersAtDeletion += stateStore.state },
                load = { COPY },
            )
            whenever(wallet.receive())
                .thenAnswer { firstRead() }
                .thenAnswer { throw WalletException.NeedsUser(failure("app_removed")) }

            assertTrue(restore.isStillInstalled(checkNotNull(restore.restore(IDENTITY, isSignerMissing = false))), case)
            assertEquals(true, stateStore.state?.isRestoredUnread, case)

            assertFalse(restore.isStillInstalled(wallet), case)
            assertNull(stateStore.state, case)
        }
        assertEquals(2, markersAtDeletion.size)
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

        assertFalse(state.isRestoredUnread || state.isEnrolledUnread || state.isSignerMissing)
        val restored = state.restored(APP_ID, isSignerMissing = true).withRingSession("session")
        assertTrue(restored.isRestoredUnread && restored.isSignerMissing)
        assertFalse(restored.isEnrolledUnread, "The backup holds whom the user blocked")
        assertFalse(restored.withSigner().isSignerMissing)
    }

    private fun failure(code: String) = mock<WalletFailure> {
        on { code() } doReturn code
        on { context() } doReturn "test"
    }

    private class MemoryStateStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = null
        var saveError: Exception? = null

        override fun load() = state

        override suspend fun save(state: PaykitEnrollmentState) {
            saveError?.let { throw it }
            this.state = state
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

        override suspend fun restore(copy: PaykitStoreCopy): String {
            restored += copy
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
