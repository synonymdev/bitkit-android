package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import to.bitkit.wear.link.WatchLinkStore
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.QuickPayDoc
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A [QuickPaySpendStore] in memory, counting as the real one does. */
class FakeQuickPaySpendStore : QuickPaySpendStore {
    var day: String? = null
    var spentCents = 0L
    var failure: Throwable? = null

    override val spent = MutableStateFlow<QuickPaySpend?>(null)

    override suspend fun reserve(
        dayKey: String,
        cents: Long,
        capCents: Long,
        ownCapCents: Long,
        peerCents: suspend (String) -> Long,
    ): String? {
        failure?.let { throw it }
        if (cents <= 0 || capCents <= 0 || ownCapCents <= 0) return null
        val isNewDay = day.let { it == null || dayKey > it }
        val counted = if (isNewDay) dayKey else checkNotNull(day)
        val spent = if (isNewDay) 0L else spentCents
        if (cents > capCents - spent - peerCents(counted) || cents > ownCapCents - spent) return null
        if (isNewDay) day = dayKey
        spentCents = spent + cents
        this.spent.value = QuickPaySpend(counted, spentCents)
        return day
    }

    override suspend fun release(dayKey: String, cents: Long) {
        failure?.let { throw it }
        if (dayKey == day) spentCents = (spentCents - cents).coerceAtLeast(0L)
        day?.let { spent.value = QuickPaySpend(it, spentCents) }
    }
}

/** The store against the real settings file, in a temporary directory. Each [open] is a new process. */
class QuickPaySpendStoreTest : BaseUnitTest() {
    private companion object {
        const val TODAY = "2026-11-28"
        const val TOMORROW = "2026-11-29"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val settingsFile by lazy { File(folder.root, "datastore/settings.preferences_pb") }
    private var scope: CoroutineScope? = null
    private var dataStore: DataStore<Preferences>? = null

    @Test
    fun `a day takes payments up to its cap and not a cent more, also after a restart`() = test {
        val sut = open().first
        assertNotNull(sut.reserve(TODAY, cents = 400, capCents = 1_000))
        assertNotNull(sut.reserve(TODAY, cents = 500, capCents = 1_000))
        close()
        val next = open().first

        assertNull(next.reserve(TODAY, cents = 101, capCents = 1_000))
        assertNotNull(next.reserve(TODAY, cents = 100, capCents = 1_000))
        assertNull(next.reserve(TODAY, cents = 1, capCents = 1_000))
        close()
    }

    @Test
    fun `a refused payment counts for nothing`() = test {
        val sut = open().first

        assertNull(sut.reserve(TODAY, cents = 1_001, capCents = 1_000))

        assertNotNull(sut.reserve(TODAY, cents = 1_000, capCents = 1_000))
        close()
    }

    @Test
    fun `a new day starts from nothing and an earlier day does not`() = test {
        val sut = open().first
        assertNotNull(sut.reserve(TOMORROW, cents = 1_000, capCents = 1_000))

        assertNull(sut.reserve(TODAY, cents = 1, capCents = 1_000))
        assertNull(sut.reserve(TOMORROW, cents = 1, capCents = 1_000))

        assertNotNull(sut.reserve("2026-11-30", cents = 1_000, capCents = 1_000))
        close()
    }

    @Test
    fun `a payment of an earlier day is counted under the day last counted`() = test {
        val sut = open().first
        assertEquals(TOMORROW, sut.reserve(TOMORROW, cents = 400, capCents = 1_000))

        assertEquals(TOMORROW, sut.reserve(TODAY, cents = 600, capCents = 1_000))
        assertNull(sut.reserve(TOMORROW, cents = 1, capCents = 1_000))
        close()
    }

    @Test
    fun `a released payment frees its cents in the day counted, and nothing in another day`() = test {
        val sut = open().first
        assertNotNull(sut.reserve(TODAY, cents = 1_000, capCents = 1_000))

        sut.release(TOMORROW, cents = 1_000)
        sut.release(TODAY, cents = 0)
        assertNull(sut.reserve(TODAY, cents = 1, capCents = 1_000))

        sut.release(TODAY, cents = 400)
        assertNull(sut.reserve(TODAY, cents = 401, capCents = 1_000))
        assertNotNull(sut.reserve(TODAY, cents = 400, capCents = 1_000))

        sut.release(TODAY, cents = 5_000)
        assertNotNull(sut.reserve(TODAY, cents = 1_000, capCents = 1_000))
        close()
    }

    @Test
    fun `a lowered cap counts what was already spent`() = test {
        val sut = open().first
        assertNotNull(sut.reserve(TODAY, cents = 800, capCents = 1_000))

        assertNull(sut.reserve(TODAY, cents = 1, capCents = 500))
        close()
    }

    @Test
    fun `nothing and less than nothing are refused`() = test {
        val sut = open().first

        assertNull(sut.reserve(TODAY, cents = 0, capCents = 1_000))
        assertNull(sut.reserve(TODAY, cents = -5, capCents = 1_000))
        assertNull(sut.reserve(TODAY, cents = 1, capCents = 0))
        assertNull(sut.reserve(TODAY, cents = Long.MAX_VALUE, capCents = 1_000))
        close()
    }

    @Test
    fun `the wallet's wipe forgets the day's spend with the settings`() = test {
        val (sut, settings) = open()
        assertNotNull(sut.reserve(TODAY, cents = 1_000, capCents = 1_000))

        settings.finishWipe()

        assertNotNull(sut.reserve(TODAY, cents = 1_000, capCents = 1_000))
        close()
    }

    @Test
    fun `the phone's spend of the counted day takes room from the cap, and the own count is published`() = test {
        val sut = open().first
        val days = mutableListOf<String>()
        val phone: suspend (String) -> Long = { day ->
            days += day
            600
        }

        assertNull(sut.reserve(TODAY, cents = 401, capCents = 1_000, peerCents = phone))
        assertNotNull(sut.reserve(TODAY, cents = 400, capCents = 1_000, peerCents = phone))

        assertEquals(listOf(TODAY, TODAY), days)
        assertEquals(QuickPaySpend(TODAY, 400), sut.spent.first())
        close()
    }

    @Test
    fun `the watch's own daily cap holds its own spend, whatever room the wallet's cap leaves`() = test {
        val sut = open().first

        assertNotNull(sut.reserve(TODAY, cents = 300, capCents = 1_000, ownCapCents = 500))
        assertNull(sut.reserve(TODAY, cents = 201, capCents = 1_000, ownCapCents = 500))
        assertNotNull(sut.reserve(TODAY, cents = 200, capCents = 1_000, ownCapCents = 500))

        assertEquals(QuickPaySpend(TODAY, 500), sut.spent.first())
        close()
    }

    @Test
    fun `the wallet's cap counts the phone's spend on top of the watch's own cap`() = test {
        val sut = open().first

        assertNull(sut.reserve(TODAY, cents = 300, capCents = 1_000, ownCapCents = 500) { 800 })
        assertNotNull(sut.reserve(TODAY, cents = 200, capCents = 1_000, ownCapCents = 500) { 800 })
        close()
    }

    @Test
    fun `the phone's spend is asked for the day last counted when the watch's date went back`() = test {
        val sut = open().first
        assertNotNull(sut.reserve(TOMORROW, cents = 100, capCents = 1_000))
        val days = mutableListOf<String>()

        sut.reserve(TODAY, cents = 100, capCents = 1_000) { day ->
            days += day
            0
        }

        assertEquals(listOf(TOMORROW), days)
        close()
    }

    @Test
    fun `the phone's count is read from its store in the same settings file while the watch's is written`() = test {
        val sut = open().first
        WatchLinkStore(checkNotNull(dataStore)).update { LinkRecord("0102030405060708", "aa", "node", "Pixel 9", 1) }
        val peer = SettingsPeerGuardStore(checkNotNull(dataStore)) { 0 }
        val phone: suspend (String) -> Long = { day -> LinkGuards.peerCents(peer.quickPay(), day) }
        peer.setQuickPay(QuickPayDoc(TODAY, 600))

        assertNull(sut.reserve(TODAY, cents = 401, capCents = 1_000, peerCents = phone))
        assertEquals(TODAY, sut.reserve(TODAY, cents = 400, capCents = 1_000, peerCents = phone))

        peer.setQuickPay(QuickPayDoc(TODAY, 0))
        assertEquals(TODAY, sut.reserve(TODAY, cents = 600, capCents = 1_000, peerCents = phone))
        assertEquals(QuickPaySpend(TODAY, 1_000), sut.spent.first())
        assertEquals(QuickPayDoc(TODAY, 0), peer.quickPay())
        close()
    }

    private fun open(): Pair<SettingsQuickPaySpendStore, SettingsStore> {
        val opened = CoroutineScope(testDispatcher + Job()).also { scope = it }
        val dataStore = settingsDataStore(opened) { settingsFile }.also { dataStore = it }
        val settings = SettingsStore(dataStore, WipeMarker(lazy { File(folder.root, "seed") }))
        return SettingsQuickPaySpendStore(dataStore) to settings
    }

    private suspend fun close() {
        scope?.coroutineContext?.job?.cancelAndJoin()
        scope = null
    }
}
