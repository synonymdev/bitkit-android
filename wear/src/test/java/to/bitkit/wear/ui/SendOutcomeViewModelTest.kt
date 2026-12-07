package to.bitkit.wear.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.repositories.SendOutcome
import to.bitkit.wear.repositories.SendOutcomeRepo
import to.bitkit.wear.security.FakeDeviceLock
import to.bitkit.wear.security.FakeForegroundMonitor
import to.bitkit.wear.security.FakeScreenMonitor
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SendOutcomeViewModelTest : BaseUnitTest() {
    private companion object {
        val SENT = SendOutcome("key-0", 21_000uL, isSent = true)
        val FAILED = SendOutcome("key-1", 500uL, isSent = false)
        val SHOWN_SENT = ShownOutcome("key-0", isSent = true, DisplayAmount("₿", "21 000"))
        val SHOWN_FAILED = ShownOutcome("key-1", isSent = false, DisplayAmount("₿", "500"))
    }

    private val sendOutcomeRepo = mock<SendOutcomeRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val outcomes = MutableStateFlow<List<SendOutcome>>(emptyList())
    private val foregroundMonitor = FakeForegroundMonitor()
    private val screenMonitor = FakeScreenMonitor()
    private val ambientMonitor = AmbientMonitor()
    private val deviceLock = FakeDeviceLock()
    private val sendMonitor = SendMonitor()

    @Before
    fun setUp() {
        whenever(sendOutcomeRepo.outcomes).thenReturn(outcomes)
        whenever { sendOutcomeRepo.consume(any()) }.doAnswer { call ->
            outcomes.update { queue -> queue.filter { it.id != call.arguments[0] } }
        }
        whenever(settingsStore.data).thenReturn(flowOf(WatchSettings()))
    }

    private fun createSut() = SendOutcomeViewModel(
        sendOutcomeRepo,
        settingsStore,
        foregroundMonitor,
        screenMonitor,
        ambientMonitor,
        deviceLock,
        sendMonitor,
    )

    @Test
    fun `an outcome shows with its amount for a moment and is then taken out`() = test {
        val sut = createSut()
        assertNull(sut.uiState.value.outcome)

        outcomes.update { listOf(SENT) }
        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)

        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 1.seconds)
        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(2.seconds)

        verify(sendOutcomeRepo).consume("key-0")
        assertNull(sut.uiState.value.outcome)
    }

    @Test
    fun `an outcome found as the app opens shows at once, and a second one after it`() = test {
        outcomes.update { listOf(FAILED, SENT) }

        val sut = createSut()

        assertEquals(SHOWN_FAILED, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        assertNull(sut.uiState.value.outcome)
    }

    @Test
    fun `an outcome cut short by leaving the app is kept, before the app reports the background, and shows again`() =
        test {
            val sut = createSut()
            outcomes.update { listOf(SENT) }
            assertEquals(SHOWN_SENT, sut.uiState.value.outcome)

            // The activity pauses 1.5 s in; the process still reads as foreground past the 2 s.
            testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 0.5.seconds)
            screenMonitor.pause(isBack = false)
            testScheduler.advanceTimeBy(1.seconds)

            assertNull(sut.uiState.value.outcome)
            verify(sendOutcomeRepo, never()).consume(any())

            screenMonitor.isResumed.value = true
            assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
            testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
            verify(sendOutcomeRepo).consume("key-0")
        }

    @Test
    fun `an outcome waits in ambient mode and shows in full once the watch wakes`() = test {
        ambientMonitor.set(true)
        val sut = createSut()
        outcomes.update { listOf(SENT) }
        testScheduler.advanceTimeBy(1.seconds * 60)
        assertNull(sut.uiState.value.outcome)
        verify(sendOutcomeRepo, never()).consume(any())

        ambientMonitor.set(false)
        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)

        // Cut short by ambient mode, it is not taken out and shows again for its whole time.
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 1.seconds)
        ambientMonitor.set(true)
        assertNull(sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR)
        verify(sendOutcomeRepo, never()).consume(any())
        ambientMonitor.set(false)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 1.seconds)
        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(2.seconds)

        verify(sendOutcomeRepo).consume("key-0")
    }

    @Test
    fun `an outcome waits while the app is off screen`() = test {
        foregroundMonitor.isForeground.update { false }
        val sut = createSut()
        outcomes.update { listOf(FAILED) }
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        assertNull(sut.uiState.value.outcome)
        verify(sendOutcomeRepo, never()).consume(any())

        foregroundMonitor.isForeground.update { true }

        assertEquals(SHOWN_FAILED, sut.uiState.value.outcome)
    }

    @Test
    fun `an outcome waits while a screen it must not cover is up, and shows once that screen is left`() = test {
        sendMonitor.holdOutcomes()
        val sut = createSut()
        outcomes.update { listOf(SENT) }
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        assertNull(sut.uiState.value.outcome)
        verify(sendOutcomeRepo, never()).consume(any())

        sendMonitor.releaseOutcomes()

        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        verify(sendOutcomeRepo).consume("key-0")
    }

    @Test
    fun `an outcome a second screen holds back waits for both`() = test {
        sendMonitor.holdOutcomes()
        sendMonitor.holdOutcomes()
        val sut = createSut()
        outcomes.update { listOf(FAILED) }

        sendMonitor.releaseOutcomes()
        assertNull(sut.uiState.value.outcome)
        sendMonitor.releaseOutcomes()

        assertEquals(SHOWN_FAILED, sut.uiState.value.outcome)
    }

    @Test
    fun `an outcome waits under the lock screen and shows in full once the watch is unlocked`() = test {
        val sut = createSut()
        outcomes.update { listOf(SENT) }
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 1.seconds)

        deviceLock.isLocked.update { true }
        assertNull(sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR + 1.seconds)
        verify(sendOutcomeRepo, never()).consume(any())

        deviceLock.isLocked.update { false }

        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
        testScheduler.advanceTimeBy(SendOutcomeViewModel.SHOWN_FOR - 1.seconds)
        verify(sendOutcomeRepo, never()).consume(any())
        testScheduler.advanceTimeBy(2.seconds)
        verify(sendOutcomeRepo).consume("key-0")
    }

    @Test
    fun `an outcome never covers a send that is under way`() = test {
        sendMonitor.begin()
        val sut = createSut()
        outcomes.update { listOf(SENT) }
        assertNull(sut.uiState.value.outcome)

        sendMonitor.end()

        assertEquals(SHOWN_SENT, sut.uiState.value.outcome)
    }
}
