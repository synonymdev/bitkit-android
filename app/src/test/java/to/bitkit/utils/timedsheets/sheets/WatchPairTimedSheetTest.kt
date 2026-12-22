package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.wearlink.LinkNode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchPairTimedSheetTest : BaseUnitTest() {
    private val settingsStore = mock<SettingsStore>()
    private val isWatchLinkEnabled = MutableStateFlow(true)
    private val walletRepo = mock<WalletRepo>()
    private val watchLinkRepo = mock<WatchLinkRepo>()
    private val watch = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = true)
    private lateinit var sut: WatchPairTimedSheet

    @Before
    fun setUp() = runBlocking {
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(watchLinkRepo.watchToOfferPairing()).thenReturn(watch)
        whenever(settingsStore.isWatchLinkEnabled).thenReturn(isWatchLinkEnabled)
        sut = WatchPairTimedSheet(settingsStore, walletRepo) { watchLinkRepo }
    }

    @Test
    fun `type is the watch pair prompt, after the wallet's own prompts and before the install prompt`() {
        assertEquals(TimedSheetType.WATCH_PAIR, sut.type)
        assertTrue(sut.priority > TimedSheetType.WATCH_INSTALL.priority)
        assertTrue(sut.priority <= TimedSheetType.HIGH_BALANCE.priority)
    }

    @Test
    fun `shows when a connected watch with bitkit can be offered and the phone has a wallet`() = test {
        assertTrue(sut.shouldShow())
    }

    @Test
    fun `does not show while the watch link is off, and then does not look for watches`() = test {
        isWatchLinkEnabled.value = false

        assertFalse(sut.shouldShow())
        verify(watchLinkRepo, never()).watchToOfferPairing()
    }

    @Test
    fun `does not show without a watch to offer`() = test {
        whenever(watchLinkRepo.watchToOfferPairing()).thenReturn(null)

        assertFalse(sut.shouldShow())
    }

    @Test
    fun `does not show without a wallet, and then does not look for watches`() = test {
        whenever(walletRepo.walletExists()).thenReturn(false)

        assertFalse(sut.shouldShow())
        verify(watchLinkRepo, never()).watchToOfferPairing()
    }

    @Test
    fun `closing it notes the watch it was shown for`() = test {
        assertTrue(sut.shouldShow())

        sut.onDismissed()

        verify(watchLinkRepo).notePairPrompt("node")
    }

    @Test
    fun `pair hands over the watch it was shown for, and leaves noting it to the pairing`() = test {
        assertTrue(sut.shouldShow())

        assertEquals("node", sut.takeOfferedNodeId())
        sut.onDismissed()

        verify(watchLinkRepo, never()).notePairPrompt(any())
    }

    @Test
    fun `follows the watches that connect, for the prompt to be checked again`() = test {
        whenever(watchLinkRepo.watchChanges).thenReturn(flowOf(Unit))

        assertEquals(listOf(Unit), sut.watchChanges().take(1).toList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `follows no watches while the watch link is off, and starts when it turns on`() = test {
        whenever(watchLinkRepo.watchChanges).thenReturn(flowOf(Unit))
        isWatchLinkEnabled.value = false
        val changes = mutableListOf<Unit>()
        val job = launch { sut.watchChanges().toList(changes) }
        runCurrent()

        assertEquals(emptyList(), changes)
        verify(watchLinkRepo, never()).watchChanges

        isWatchLinkEnabled.value = true
        runCurrent()

        assertEquals(listOf(Unit), changes)
        job.cancel()
    }

    @Test
    fun `closing it without a watch found notes nothing`() = test {
        whenever(watchLinkRepo.watchToOfferPairing()).thenReturn(null)
        sut.shouldShow()

        sut.onDismissed()

        verify(watchLinkRepo, never()).notePairPrompt(any())
    }
}
