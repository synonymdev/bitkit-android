package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.wearlink.LinkNode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchPairTimedSheetTest : BaseUnitTest() {
    private val walletRepo = mock<WalletRepo>()
    private val watchLinkRepo = mock<WatchLinkRepo>()
    private val watch = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = true)
    private lateinit var sut: WatchPairTimedSheet

    @Before
    fun setUp() = runBlocking {
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(watchLinkRepo.watchToOfferPairing()).thenReturn(watch)
        sut = WatchPairTimedSheet(walletRepo) { watchLinkRepo }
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

        assertEquals(listOf(Unit), sut.watchChanges().toList())
    }

    @Test
    fun `closing it without a watch found notes nothing`() = test {
        whenever(watchLinkRepo.watchToOfferPairing()).thenReturn(null)
        sut.shouldShow()

        sut.onDismissed()

        verify(watchLinkRepo, never()).notePairPrompt(any())
    }
}
