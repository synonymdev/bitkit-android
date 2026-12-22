package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.wearlink.LinkNode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchInstallTimedSheetTest : BaseUnitTest() {
    private val settingsStore = mock<SettingsStore>()
    private val walletRepo = mock<WalletRepo>()
    private val watchLinkRepo = mock<WatchLinkRepo>()
    private val settingsFlow = MutableStateFlow(SettingsData())
    private val isWatchLinkEnabled = MutableStateFlow(true)
    private val watch = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = false)
    private lateinit var sut: WatchInstallTimedSheet

    @Before
    fun setUp() = runBlocking {
        whenever(settingsStore.data).thenReturn(settingsFlow)
        whenever(settingsStore.update(any())).then {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsFlow.value = transform(settingsFlow.value)
            flowOf(settingsFlow.value)
        }
        whenever(settingsStore.isWatchLinkEnabled).thenReturn(isWatchLinkEnabled)
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(watchLinkRepo.watchWithoutApp()).thenReturn(watch)
        sut = WatchInstallTimedSheet(settingsStore, walletRepo) { watchLinkRepo }
    }

    @Test
    fun `type is the watch install prompt, last of all`() {
        assertEquals(TimedSheetType.WATCH_INSTALL, sut.type)
        assertTrue(TimedSheetType.entries.all { it == sut.type || it.priority > sut.priority })
    }

    @Test
    fun `shows when a connected watch has no bitkit and the phone has a wallet`() = test {
        assertTrue(sut.shouldShow())
    }

    @Test
    fun `does not show while the watch link is off, and then does not look for watches`() = test {
        isWatchLinkEnabled.value = false

        assertFalse(sut.shouldShow())
        verify(watchLinkRepo, never()).watchWithoutApp()
    }

    @Test
    fun `does not show without a watch that lacks bitkit`() = test {
        whenever(watchLinkRepo.watchWithoutApp()).thenReturn(null)

        assertFalse(sut.shouldShow())
    }

    @Test
    fun `does not show without a wallet, and then does not look for watches`() = test {
        whenever(walletRepo.walletExists()).thenReturn(false)

        assertFalse(sut.shouldShow())
        verify(watchLinkRepo, never()).watchWithoutApp()
    }

    @Test
    fun `shows once`() = test {
        sut.onDismissed()

        assertTrue(settingsFlow.value.watchInstallPromptSeen)
        assertFalse(sut.shouldShow())
    }
}
