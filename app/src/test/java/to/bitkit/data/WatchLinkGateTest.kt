package to.bitkit.data

import app.cash.turbine.test
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.wearlink.LinkRecord
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchLinkGateTest : BaseUnitTest() {
    private val isEnabled = MutableStateFlow(false)
    private val settingsStore = mock<SettingsStore>()
    private val store = WatchLinkStore(InMemoryDataStore(WatchLinkData()))

    @Test
    fun `the link runs while pairings are allowed, and past that until the paired watch is gone`() = test {
        whenever(settingsStore.isWatchLinkEnabled).thenReturn(isEnabled)
        val record = LinkRecord("pairing", "peer", "node", "Pixel Watch", pairedAtMs = 1)

        WatchLinkGate(settingsStore, store).isActive.test {
            assertFalse(awaitItem())
            isEnabled.value = true
            assertTrue(awaitItem())
            store.update { record }
            isEnabled.value = false
            expectNoEvents()
            store.update { null }
            assertFalse(awaitItem())
        }
    }
}
