package to.bitkit.wear.data

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.OpenSend
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An [UncertainSendStore] in memory. */
class FakeUncertainSendStore : UncertainSendStore {
    val sends = mutableMapOf<String, UncertainSend>()
    var failure: Throwable? = null

    override val open = MutableStateFlow<List<OpenSend>>(emptyList())

    override suspend fun begin(send: UncertainSend): Boolean {
        failure?.let { throw it }
        return (sends.put(send.key, send.copy(sparkPayee = send.sparkPayee?.lowercase())) != null).also { publish() }
    }

    override suspend fun settle(key: String) {
        failure?.let { throw it }
        sends.remove(key)
        publish()
    }

    private fun publish() = open.update {
        sends.values.map { OpenSend(it.key, it.paymentHash, it.sparkPayee, it.expiresAtSecs?.toLong()) }
    }

    override suspend fun transferKeys(sparkPayee: String): List<String> {
        failure?.let { throw it }
        return sends.values.filter { it.sparkPayee == sparkPayee.lowercase() }.map { it.key }.reversed()
    }

    val watchedSends = mutableMapOf<String, WatchedSend>()
    var watchFailure: Throwable? = null

    override suspend fun watch(send: WatchedSend) {
        watchFailure?.let { throw it }
        watchedSends[send.id] = send
    }

    override suspend fun watched(): List<WatchedSend> {
        watchFailure?.let { throw it }
        return watchedSends.values.reversed()
    }

    override suspend fun resolve(id: String, outcome: WatchedOutcome): Boolean {
        watchFailure?.let { throw it }
        val send = watchedSends[id]?.takeIf { it.outcome == null } ?: return false
        watchedSends[id] = send.copy(outcome = outcome)
        return true
    }

    var unwatchFailure: Throwable? = null

    override suspend fun unwatch(id: String): Boolean {
        (unwatchFailure ?: watchFailure)?.let { throw it }
        return watchedSends.remove(id) != null
    }
}

/** The store against the real settings file, in a temporary directory. Each [open] is a new process. */
class UncertainSendStoreTest : BaseUnitTest() {
    private companion object {
        const val PAYEE = "03a1b2c3d4e5f60718293a4b5c6d7e8f9001122334455667788990aabbccddeeff"
        val HASH = "ab".repeat(32)
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val settingsFile by lazy { File(folder.root, "datastore/settings.preferences_pb") }
    private var scope: CoroutineScope? = null
    private var now = 1_000uL

    @Test
    fun `a noted transfer keeps its key for its payee in either case, also after a restart`() = test {
        assertFalse(open().first.begin(UncertainSend("key-a", sparkPayee = PAYEE)))
        close()
        val sut = open().first

        assertEquals(listOf("key-a"), sut.transferKeys(PAYEE))
        assertEquals(listOf("key-a"), sut.transferKeys(PAYEE.uppercase()))
        assertTrue(sut.transferKeys("02other").isEmpty())
        close()
    }

    @Test
    fun `every transfer noted for one payee is told, the newest first`() = test {
        val sut = open().first
        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))
        now += 10uL
        sut.begin(UncertainSend("key-b", sparkPayee = PAYEE.uppercase()))

        assertEquals(listOf("key-b", "key-a"), sut.transferKeys(PAYEE))
        close()
    }

    @Test
    fun `noting a send again tells that an earlier attempt used its key`() = test {
        val sut = open().first
        val send = UncertainSend("key-0", expiresAtSecs = 2_000uL)

        assertFalse(sut.begin(send))
        close()

        assertTrue(open().first.begin(send))
        close()
    }

    @Test
    fun `a settled send is forgotten`() = test {
        val sut = open().first
        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))
        sut.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL))

        sut.settle("key-a")
        sut.settle("key-0")
        sut.settle("unknown")

        assertTrue(sut.transferKeys(PAYEE).isEmpty())
        assertFalse(sut.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL)))
        close()
    }

    @Test
    fun `an invoice's send is kept for a day after the invoice expired, and a transfer for good`() = test {
        val sut = open().first
        sut.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL))
        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))

        now = 2_000uL + SettingsUncertainSendStore.EXPIRED_KEPT_SECS - 1uL
        sut.begin(UncertainSend("other-1", expiresAtSecs = now + 10uL))
        assertTrue(sut.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL)))

        now = 2_000uL + SettingsUncertainSendStore.EXPIRED_KEPT_SECS
        sut.begin(UncertainSend("other-2", expiresAtSecs = now + 10uL))
        assertFalse(sut.begin(UncertainSend("key-0", expiresAtSecs = 2_000uL)))
        assertEquals(listOf("key-a"), sut.transferKeys(PAYEE))
        close()
    }

    @Test
    fun `it keeps the newest sends when there are too many`() = test {
        val sut = open().first
        val count = SettingsUncertainSendStore.MAX_SENDS + 1

        repeat(count) {
            now = 1_000uL + it.toULong()
            sut.begin(UncertainSend("key-$it", sparkPayee = "02payee$it"))
        }

        assertTrue(sut.transferKeys("02payee0").isEmpty())
        assertEquals(listOf("key-1"), sut.transferKeys("02payee1"))
        assertEquals(listOf("key-${count - 1}"), sut.transferKeys("02payee${count - 1}"))
        close()
    }

    @Test
    fun `the wallet's wipe forgets the sends with the settings`() = test {
        val (sut, settings) = open()
        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))

        settings.finishWipe()

        assertTrue(sut.transferKeys(PAYEE).isEmpty())
        close()
    }

    @Test
    fun `a watched send is remembered with its quickpay count, also after a restart, until it is forgotten`() = test {
        val first = open().first
        first.watch(WatchedSend("key-0", quickPayDay = "2026-11-28", quickPayCents = 50))
        first.watch(WatchedSend("key-a"))
        close()
        val sut = open().first

        assertEquals(
            setOf(WatchedSend("key-0", "2026-11-28", 50), WatchedSend("key-a")),
            sut.watched().toSet(),
        )
        assertTrue(sut.unwatch("key-0"))
        assertFalse(sut.unwatch("key-0"))
        assertEquals(listOf(WatchedSend("key-a")), sut.watched())
        close()
    }

    @Test
    fun `a watched send keeps its outcome and its count across a restart, until it is forgotten`() = test {
        val first = open().first
        first.watch(WatchedSend("key-0", quickPayDay = "2026-11-28", quickPayCents = 50))
        first.watch(WatchedSend("key-1"))
        assertTrue(first.resolve("key-0", WatchedOutcome(isSent = true, amountSats = 1_000uL)))
        assertTrue(first.resolve("key-1", WatchedOutcome(isSent = false, amountSats = 21uL)))
        // An outcome is noted once, and only for a send that is remembered.
        assertFalse(first.resolve("key-0", WatchedOutcome(isSent = false, amountSats = 1_000uL)))
        assertFalse(first.resolve("unknown", WatchedOutcome(isSent = true, amountSats = 1uL)))
        close()
        val sut = open().first

        assertEquals(
            setOf(
                WatchedSend("key-0", "2026-11-28", 50, WatchedOutcome(isSent = true, amountSats = 1_000uL)),
                WatchedSend("key-1", outcome = WatchedOutcome(isSent = false, amountSats = 21uL)),
            ),
            sut.watched().toSet(),
        )
        assertTrue(sut.unwatch("key-0"))
        assertEquals(listOf("key-1"), sut.watched().map { it.id })
        close()
    }

    @Test
    fun `watched sends do not mix with the noted ones`() = test {
        val sut = open().first
        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))
        sut.watch(WatchedSend("key-a"))

        sut.settle("key-a")
        assertEquals(listOf(WatchedSend("key-a")), sut.watched())

        sut.begin(UncertainSend("key-a", sparkPayee = PAYEE))
        sut.unwatch("key-a")
        assertEquals(listOf("key-a"), sut.transferKeys(PAYEE))
        close()
    }

    @Test
    fun `only the newest watched sends are kept, each for thirty days`() = test {
        val sut = open().first
        repeat(SettingsUncertainSendStore.MAX_WATCHED + 1) {
            now = 1_000uL + it.toULong()
            sut.watch(WatchedSend("key-$it"))
        }
        val kept = sut.watched().map { it.id }
        assertEquals(SettingsUncertainSendStore.MAX_WATCHED, kept.size)
        assertEquals("key-${SettingsUncertainSendStore.MAX_WATCHED}", kept.first())
        assertFalse("key-0" in kept)

        now = 1_001uL + SettingsUncertainSendStore.WATCHED_KEPT_SECS
        assertFalse("key-1" in sut.watched().map { it.id })
        assertTrue("key-2" in sut.watched().map { it.id })
        close()
    }

    @Test
    fun `the wallet's wipe forgets the watched sends`() = test {
        val (sut, settings) = open()
        sut.watch(WatchedSend("key-0", quickPayDay = "2026-11-28", quickPayCents = 50))

        settings.finishWipe()

        assertTrue(sut.watched().isEmpty())
        close()
    }

    @Test
    fun `an invoice's send is noted with its payment hash and listed for the phone, also after a restart`() = test {
        open().first.begin(UncertainSend("key-0", expiresAtSecs = 5_000uL, paymentHash = HASH))
        close()
        val sut = open().first

        assertEquals(
            listOf(OpenSend("key-0", paymentHash = HASH, expiresAtSecs = 5_000, startedAtSecs = 1_000)),
            sut.open.first(),
        )
        sut.settle("key-0")
        assertTrue(sut.open.first().isEmpty())
        close()
    }

    @Test
    fun `a note written before payment hashes were kept is still read`() = test {
        val opened = CoroutineScope(testDispatcher + Job()).also { scope = it }
        val dataStore = settingsDataStore(opened) { settingsFile }
        dataStore.edit { it[stringSetPreferencesKey("uncertain_sends")] = setOf("key-old||5000|900") }
        val sut = SettingsUncertainSendStore(dataStore) { now }

        assertEquals(listOf(OpenSend("key-old", expiresAtSecs = 5_000, startedAtSecs = 900)), sut.open.first())
        assertTrue(sut.begin(UncertainSend("key-old")))
        close()
    }

    private fun open(): Pair<SettingsUncertainSendStore, SettingsStore> {
        val opened = CoroutineScope(testDispatcher + Job()).also { scope = it }
        val dataStore = settingsDataStore(opened) { settingsFile }
        val settings = SettingsStore(dataStore, WipeMarker(lazy { File(folder.root, "seed") }))
        return SettingsUncertainSendStore(dataStore) { now } to settings
    }

    private suspend fun close() {
        scope?.coroutineContext?.job?.cancelAndJoin()
        scope = null
    }
}
