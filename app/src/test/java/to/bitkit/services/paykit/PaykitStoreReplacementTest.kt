package to.bitkit.services.paykit

import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.data.keychain.KeychainError
import to.bitkit.di.json
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitStoreReplacementTest : BaseUnitTest() {
    companion object {
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private val IDENTITY_BYTES = checkNotNull(PubkyPublicKeyFormat.toBytes(IDENTITY))
        private val APP_ID = ByteArray(16) { 7 }
        private val SIGNER_ID = byteArrayOf(1)
        private val OWN = PaykitStoreCopy(APP_ID, 1uL, 2uL, byteArrayOf(5))
        private val OTHER_PHONES = PaykitStoreCopy(APP_ID, 1uL, 2uL, byteArrayOf(6))
        private val INSTALLED = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID).read()
        private val REPLACED = listOf("load", "close", "load", "aside", "backup", "restore", "keep")
    }

    private val calls = mutableListOf<String>()
    private val names = mutableListOf<String>()
    private val steps = FakeSteps()
    private val stateStore = MemoryStateStore()
    private val sut = PaykitStoreReplacement(
        steps = steps,
        stateStore = stateStore,
        restore = PaykitStoreRestore(
            steps = steps,
            stateStore = stateStore,
            deleteStore = { error("Nothing may be deleted") },
            load = { error("The backup is loaded for the replacement") },
            signerId = { SIGNER_ID },
        ),
    )

    private val unreadable get() = WalletException.Storage(StorageException.Corrupt())

    /** Every start reads the marker as it was left. */
    private suspend fun start(back: PaykitTakenBack? = null) = sut.open(checkNotNull(stateStore.state), back)

    @Test
    fun `an app opens from its own store, and nothing else is asked for`() = test {
        assertEquals("loaded", start())

        assertEquals(listOf("load"), calls)
        assertEquals(INSTALLED, stateStore.state)
    }

    @Test
    fun `whatever else keeps a store closed leaves it and its marker as they are, however often it happens`() = test {
        val temporary = listOf(
            WalletException.Storage(StorageException.Full()),
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.Storage(StorageException.InUse()),
            WalletException.Storage(StorageException.Unknown()),
            StorageException.Unavailable(),
            KeychainError.FailedToLoad("key"),
            WalletException.RetryLater(failure("transport_no_connection")),
            WalletException.OutcomeUnknown(failure("no_answer")),
            WalletException.Recovery(failure("paused")),
            WalletException.NeedsUser(failure("backup_unusable")),
            WalletException.NotJoined(),
            WalletException.RuntimeUnavailable(),
            WalletException.UpdateRequired(),
            WalletException.Closed(),
            OutOfMemoryError(),
            AppError("Unknown"),
        )
        for (error in temporary) {
            for (errors in listOf(listOf(error), listOf(unreadable, error))) {
                calls.clear()
                repeat(5) {
                    steps.loadErrors += errors
                    assertEquals(error, assertFailsWith<Throwable> { start() })
                }

                assertEquals(setOf("load", "close").take(errors.size).toSet(), calls.toSet(), "$errors")
                assertEquals(INSTALLED, stateStore.state, "$errors")
            }
        }

        assertEquals("loaded", start())
    }

    @Test
    fun `a store that reads again once its file was opened anew stays`() = test {
        steps.loadErrors += unreadable

        assertEquals("loaded", start())

        assertEquals(listOf("load", "close", "load"), calls)
        assertEquals(INSTALLED, stateStore.state)
    }

    @Test
    fun `a store that stays unreadable goes aside, and its app goes on from the copy this phone stored last`() = test {
        stateStore.state = INSTALLED.withRingSession("session")
        steps.loadErrors += listOf(unreadable, unreadable)
        var markerAtMove: PaykitEnrollmentState? = null
        steps.onSetAside = { markerAtMove = stateStore.state }

        assertEquals("restored", start())

        assertEquals(REPLACED, calls)
        // Named before it moves, so a start cut short goes on there.
        assertEquals("${APP_ID.toHex()}-1", markerAtMove?.refusedStore)
        assertEquals(listOf("${APP_ID.toHex()}-1"), names)
        val state = assertNotNull(stateStore.state)
        assertNull(state.refusedStore)
        assertTrue(state.isReplacement)
        // Read as an installed one: when it turns out removed, the files beside its store stay.
        assertFalse(state.isRestoredUnread)
        assertEquals(APP_ID.toHex(), state.appId)
        assertEquals("session", state.ringSession)
        assertEquals(SIGNER_ID.toHex(), state.missingSignerId)
        assertTrue(steps.closed.isEmpty())
    }

    @Test
    fun `what changes while a store is replaced, or opens again, is kept`() = test {
        val endSession = { stateStore.state = stateStore.state?.withoutRingSession() }
        val moments = listOf(
            { steps.onLoad = endSession },
            { steps.onSetAside = endSession },
            { steps.onRestore = endSession },
        )
        for ((index, atMoment) in moments.withIndex()) {
            stateStore.state = INSTALLED.withRingSession("session")
            steps.hasReplaced = false
            atMoment()
            steps.loadErrors += listOf(unreadable, unreadable)

            assertEquals("restored", start(), "$index")

            assertEquals(true, stateStore.state?.isReplacement, "$index")
            assertNull(stateStore.state?.ringSession, "$index")
            steps.onLoad = {}
            steps.onSetAside = {}
            steps.onRestore = {}
        }

        stateStore.state = INSTALLED.withRingSession("session").replaced()
        steps.onLoad = endSession
        assertEquals("loaded", start())
        assertEquals(false, stateStore.state?.isReplacement)
        assertNull(stateStore.state?.ringSession)
    }

    @Test
    fun `without a backup paykit can use the identity needs a new app, and the store stays aside`() = test {
        val cases = mapOf<String, () -> Unit>(
            "None" to { steps.backup = null },
            "Another app's" to { steps.backup = PaykitStoreCopy(ByteArray(16), 1uL, 2uL, OWN.data) },
            "Refused" to { steps.restoreError = WalletException.NeedsUser(failure("backup_unusable")) },
        )
        for ((case, stub) in cases) {
            names.clear()
            steps.hasReplaced = false
            steps.backup = OWN
            steps.restoreError = null
            stateStore.state = INSTALLED
            stub()
            steps.loadErrors += listOf(unreadable, unreadable)

            assertNull(start(), case)

            assertEquals(1, names.size, case)
            // Kept until the new app has its own marker.
            assertEquals(names.single(), stateStore.state?.refusedStore, case)
            assertEquals(APP_ID.toHex(), stateStore.state?.appId, case)
        }
    }

    @Test
    fun `while the backup or the restore can't be had nothing opens, and the next start goes on there`() = test {
        val offline = AppError("offline")
        steps.loadErrors += listOf(unreadable, unreadable)
        steps.backupError = offline
        assertEquals(offline, assertFailsWith<AppError> { start() })
        assertEquals(listOf("load", "close", "load", "aside", "backup"), calls)

        steps.backupError = null
        val temporary = listOf(
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.Storage(StorageException.Corrupt()),
            WalletException.RetryLater(failure("not_now")),
        )
        for (error in temporary) {
            calls.clear()
            steps.restoreError = error
            assertEquals(error, assertFailsWith<WalletException> { start() })
            assertEquals(listOf("aside", "backup", "restore"), calls, "$error")
        }

        steps.restoreError = null
        assertEquals("restored", start())
        assertEquals(1, names.toSet().size)
    }

    @Test
    fun `a copy this phone didn't store last leaves the app to the other phone, until the user goes on here`() = test {
        steps.backup = OTHER_PHONES
        steps.loadErrors += listOf(unreadable, unreadable)
        repeat(2) {
            assertFailsWith<PaykitOnOtherPhone> { start() }
        }
        assertFalse("restore" in calls)
        assertEquals(1, names.toSet().size)

        val ofAnotherApp = PaykitStoreCopy(ByteArray(16), 1uL, 2uL, byteArrayOf(6))
        assertFailsWith<PaykitOnOtherPhone> { start(PaykitTakenBack(IDENTITY, ofAnotherApp)) }

        assertEquals("restored", start(PaykitTakenBack(IDENTITY, OTHER_PHONES)))
        assertEquals(listOf(OTHER_PHONES), steps.restored)
        assertTrue(assertNotNull(stateStore.state).isReplacement)
    }

    @Test
    fun `the other phone's copy paykit can't use makes way for a new app once the user goes on here`() = test {
        steps.backup = OTHER_PHONES
        steps.restoreError = WalletException.NeedsUser(failure("backup_unusable"))
        steps.loadErrors += listOf(unreadable, unreadable)
        assertFailsWith<PaykitOnOtherPhone> { start() }

        assertNull(start(PaykitTakenBack(IDENTITY, OTHER_PHONES)))
    }

    @Test
    fun `a start of the app replaces a store once, however often it breaks, and the next one tries again`() = test {
        steps.loadErrors += listOf(unreadable, unreadable)
        assertEquals("restored", start())

        calls.clear()
        repeat(3) {
            steps.loadErrors += listOf(unreadable, unreadable)
            assertTrue(PaykitStoreReplacement.isUnreadable(assertFailsWith<WalletException> { start() }))
        }
        assertEquals(setOf("load", "close"), calls.toSet())
        assertEquals(1, names.size)

        calls.clear()
        steps.hasReplaced = false
        steps.loadErrors += listOf(unreadable, unreadable)
        assertEquals("restored", start())
        assertEquals(REPLACED, calls)
        assertEquals(true, stateStore.state?.isReplacement)

        calls.clear()
        assertEquals("loaded", start())
        assertEquals(listOf("load", "keep"), calls)
        assertEquals(false, stateStore.state?.isReplacement)
        assertEquals(listOf("${APP_ID.toHex()}-1", "${APP_ID.toHex()}-2"), names)
    }

    @Test
    fun `a wallet whose marker can't be saved is closed, and the next start restores it again`() = test {
        steps.loadErrors += listOf(unreadable, unreadable)
        steps.onRestore = { stateStore.saveError = AppError("full") }
        assertFailsWith<AppError> { start() }
        assertEquals(listOf("restored"), steps.closed)

        steps.onRestore = {}
        stateStore.saveError = null
        assertEquals("restored", start())
        assertEquals(listOf(OWN, OWN), steps.restored)
    }

    @Test
    fun `a wallet never opens from a backup before the payments left open are kept`() = test {
        steps.loadErrors += listOf(unreadable, unreadable)
        steps.keepError = AppError("full")
        assertFailsWith<AppError> { start() }
        assertEquals(listOf("restored"), steps.closed)
        assertNotNull(stateStore.state?.refusedStore)

        steps.keepError = null
        assertEquals("restored", start())
        assertNull(stateStore.state?.refusedStore)

        // They were kept then, so the next open doesn't depend on it.
        steps.keepError = AppError("full")
        assertEquals("loaded", start())
        assertEquals(true, stateStore.state?.isReplacement)
    }

    @Test
    fun `an enrollment without an app has no store to open`() = test {
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY)

        assertNull(start())

        assertTrue(calls.isEmpty())
    }

    @Test
    fun `an enrollment saved before stores were replaced has none that is`() {
        val saved = """{"reference":"aa","clientKey":"bb","authSecret":"cc","appId":"dd"}"""

        val state = json.decodeFromString<PaykitEnrollmentState>(saved)

        assertNull(state.refusedStore)
        assertFalse(state.isReplacement)
    }

    private fun failure(code: String) = mock<WalletFailure> {
        on { code() } doReturn code
        on { context() } doReturn "test"
    }

    private class MemoryStateStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = INSTALLED
        var saveError: Exception? = null

        override fun load(): PaykitEnrollmentState? = state

        override suspend fun save(
            wipesBefore: Int,
            make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
        ): PaykitEnrollmentState? = make(state)?.also {
            saveError?.let { error -> throw error }
            state = it
        }

        override suspend fun delete() {
            state = null
        }
    }

    private inner class FakeSteps : PaykitStoreReplacementSteps<String>, PaykitStoreRestoreSteps<String> {
        val loadErrors = ArrayDeque<Throwable>()
        var backup: PaykitStoreCopy? = OWN
        var backupError: Exception? = null
        var restoreError: WalletException? = null
        var keepError: Exception? = null
        var onLoad: () -> Unit = {}
        var onSetAside: () -> Unit = {}
        var onRestore: () -> Unit = {}
        val restored = mutableListOf<PaykitStoreCopy>()
        val closed = mutableListOf<String>()

        /** What a start of the app forgets. */
        var hasReplaced = false

        override suspend fun load(appId: ByteArray): String {
            calls += "load"
            assertEquals(APP_ID.toHex(), appId.toHex())
            onLoad()
            loadErrors.removeFirstOrNull()?.let { throw it }
            return "loaded"
        }

        override fun closeDatabase() {
            calls += "close"
        }

        override fun mayReplace() = !hasReplaced.also { hasReplaced = true }

        override fun asideName(appId: String) = "$appId-${names.toSet().size + 1}"

        override suspend fun setAside(name: String) {
            calls += "aside"
            names += name
            onSetAside()
        }

        override suspend fun backup(identity: ByteArray): PaykitStoreCopy? {
            calls += "backup"
            assertEquals(IDENTITY_BYTES.toHex(), identity.toHex())
            backupError?.let { throw it }
            return backup
        }

        override fun isOwn(copy: PaykitStoreCopy) = copy === OWN

        override suspend fun keepUnfinished() {
            calls += "keep"
            keepError?.let { throw it }
        }

        override suspend fun restore(copy: PaykitStoreCopy): String {
            calls += "restore"
            restored += copy
            onRestore()
            restoreError?.let { throw it }
            return "restored"
        }

        override suspend fun isRemoved(wallet: String): Boolean = error("Not asked")

        override suspend fun close(wallet: String) {
            closed += wallet
        }
    }
}
