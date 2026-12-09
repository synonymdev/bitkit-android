package to.bitkit.ui.sheets.watch

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.QuickPayAuthorization
import to.bitkit.repositories.QuickPayChange
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchQuickPayViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val settingsStore: SettingsStore = mock()
    private val quickPayRepo: QuickPayRepo = mock()
    private val watchLinkRepo: WatchLinkRepo = mock()
    private val settings = MutableStateFlow(SettingsData())
    private val pendingCheck = MutableStateFlow<QuickPayAuthorization?>(null)
    private val spent = MutableStateFlow<Long?>(null)

    private lateinit var sut: WatchQuickPayViewModel

    @Before
    fun setUp() {
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.common__error_body)).thenReturn("Unknown error")
        whenever(settingsStore.data).thenReturn(settings)
        whenever(quickPayRepo.pendingSettingsChange).thenReturn(pendingCheck)
        whenever(quickPayRepo.requestSettingsChange(any())).thenReturn(CompletableDeferred(Result.success(Unit)))
        whenever { quickPayRepo.applyAuthorizedSettingsChange(any()) }.thenReturn(Result.success(Unit))
        whenever(watchLinkRepo.watchSpentTodayCents).thenReturn(spent)
        sut = WatchQuickPayViewModel(context, settingsStore, quickPayRepo, watchLinkRepo)
    }

    @Test
    fun `watch quickpay is off by default and shows the phone's own state`() = test {
        val state = loadedState()

        assertFalse(state.isEnabled)
        assertFalse(state.isPhoneQuickPayEnabled)
        assertNull(state.spentTodayCents)
    }

    @Test
    fun `the state mirrors the stored watch limits, the watch's spend and the open check`() = test {
        val check = QuickPayAuthorization(QuickPayChange.WatchAmount(20), useBiometrics = false)
        settings.value = SettingsData(
            isQuickPayEnabled = true,
            isWatchQuickPayEnabled = true,
            watchQuickPayAmount = 1,
            watchQuickPayDailyLimitMultiplier = 3,
        )
        pendingCheck.value = check
        spent.value = 125

        val state = loadedState()

        assertTrue(state.isEnabled)
        assertTrue(state.isPhoneQuickPayEnabled)
        assertEquals(1, state.amount)
        assertEquals(3, state.dailyLimitMultiplier)
        assertEquals(125L, state.spentTodayCents)
        assertSame(check, state.authorization)
    }

    @Test
    fun `changes go to the repo's settings queue as watch changes, in tap order`() = test {
        sut.setEnabled(true)
        sut.setAmount(10)
        sut.setDailyLimitMultiplier(3)

        inOrder(quickPayRepo) {
            verify(quickPayRepo).requestSettingsChange(QuickPayChange.WatchEnabled(true))
            verify(quickPayRepo).requestSettingsChange(QuickPayChange.WatchAmount(10))
            verify(quickPayRepo).requestSettingsChange(QuickPayChange.WatchDailyLimitMultiplier(3))
        }
    }

    @Test
    fun `verifying saves the shown check and cancelling closes it`() = test {
        val check = QuickPayAuthorization(QuickPayChange.WatchEnabled(true), useBiometrics = true)

        sut.onAuthorized(check)
        sut.onAuthorizationCancelled()

        verify(quickPayRepo).applyAuthorizedSettingsChange(check)
        verify(quickPayRepo).cancelSettingsChange()
    }

    private fun TestScope.loadedState(): WatchQuickPayUiState {
        backgroundScope.launch { sut.uiState.collect {} }
        runCurrent()
        return sut.uiState.value
    }
}
