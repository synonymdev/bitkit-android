package to.bitkit.ui.settings.lightning

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.AppHealthState
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.LogsRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SpendingSettingsViewModelTest : BaseUnitTest() {

    private val lightningRepo = mock<LightningRepo>()
    private val sparkRepo = mock<SparkRepo>()

    private val lightningState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
    private val sparkState = MutableStateFlow(SparkState())

    @Before
    fun setUp() {
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(sparkRepo.state).thenReturn(sparkState)
    }

    @Test
    fun `connects until the wallet runs, then shows no spark wallet`() = test {
        val sut = createViewModel()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isConnecting)

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isConnecting)
        assertNull(sut.uiState.value.spark)
    }

    @Test
    fun `keeps the spark wallet listed while the node restarts`() = test {
        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sparkState.value = SparkState(hasReadState = true, balanceSats = 21_000uL)
        val sut = createViewModel()
        advanceUntilIdle()

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isConnecting)
        assertEquals(21_000uL, sut.uiState.value.spark?.balanceSats)
    }

    @Test
    fun `pull to refresh reads spark and syncs the wallet`() = test {
        val sut = createViewModel()

        sut.onPullToRefresh()
        advanceUntilIdle()

        verify(sparkRepo).refreshState()
        verify(lightningRepo).sync()
        assertFalse(sut.uiState.value.isRefreshing)
    }

    private fun createViewModel() = SpendingSettingsViewModel(
        context = mock<Context>(),
        bgDispatcher = testDispatcher,
        lightningRepo = lightningRepo,
        logsRepo = mock<LogsRepo>(),
        sparkRepo = sparkRepo,
        sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn MutableStateFlow(SparkExitState()) },
        healthRepo = mock<HealthRepo> { on { healthState } doReturn MutableStateFlow(AppHealthState()) },
    )
}
