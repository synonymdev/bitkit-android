package to.bitkit.ui.settings.lightning

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.BalanceState
import to.bitkit.models.HealthState
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.AppHealthState
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.LogsRepo
import to.bitkit.repositories.SparkExitEarlierAddress
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SpendingSettingsViewModelTest : BaseUnitTest() {

    private val lightningRepo = mock<LightningRepo>()
    private val sparkRepo = mock<SparkRepo>()

    private val lightningState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
    private val balanceState = MutableStateFlow(BalanceState())
    private val healthState = MutableStateFlow(AppHealthState())
    private val sparkState = MutableStateFlow(SparkState())
    private val exitState = MutableStateFlow(SparkExitState())

    @Before
    fun setUp() {
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(sparkRepo.state).thenReturn(sparkState)
    }

    @Test
    fun `the spinner follows spark, not the node`() = test {
        val sut = createViewModel()
        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sparkState.value = SparkState(isSupported = true)
        advanceUntilIdle()
        assertEquals(SpendingStatus.CONNECTING, sut.uiState.value.status)

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        sparkState.value = SparkState(isSupported = true, hasStartFailed = true)
        advanceUntilIdle()
        assertEquals(SpendingStatus.UNREACHABLE, sut.uiState.value.status)
    }

    @Test
    fun `spark is unreachable while the device is offline`() = test {
        healthState.value = AppHealthState(internet = HealthState.ERROR)
        sparkState.value = SparkState(isSupported = true)
        val sut = createViewModel()
        advanceUntilIdle()

        assertEquals(SpendingStatus.UNREACHABLE, sut.uiState.value.status)
    }

    @Test
    fun `is empty only with spark known to be unused and no channel funds`() = test {
        val sut = createViewModel()
        advanceUntilIdle()
        assertEquals(SpendingStatus.EMPTY, sut.uiState.value.status)
        assertNull(sut.uiState.value.spark)

        balanceState.value = BalanceState(totalLightningSats = 50_000uL)
        advanceUntilIdle()

        assertEquals(SpendingStatus.LISTED, sut.uiState.value.status)
        assertEquals(50_000uL, sut.uiState.value.spendingSats)
    }

    @Test
    fun `keeps the spark wallet listed while the node restarts`() = test {
        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sparkState.value = SparkState(hasReadState = true, balanceSats = 21_000uL)
        val sut = createViewModel()
        advanceUntilIdle()

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceUntilIdle()

        assertEquals(SpendingStatus.LISTED, sut.uiState.value.status)
        assertEquals(21_000uL, sut.uiState.value.spark?.balanceSats)
    }

    @Test
    fun `retry and pull to refresh start an unreachable spark again, also offline`() = test {
        healthState.value = AppHealthState(internet = HealthState.ERROR)
        sparkState.value = SparkState(isSupported = true, hasStartFailed = true)
        val sut = createViewModel()
        advanceUntilIdle()

        sut.onRetry()
        verify(sparkRepo).retryStart()

        sut.onPullToRefresh()
        advanceUntilIdle()
        verify(sparkRepo, times(2)).retryStart()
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

    @Test
    fun `the balance shows beside spark only while channels hold part of it`() = test {
        sparkState.value = SparkState(isSupported = true, isReady = true, hasReadState = true, balanceSats = 21_000uL)
        balanceState.value = BalanceState(totalLightningSats = 21_000uL)
        val sut = createViewModel()
        advanceUntilIdle()
        assertNull(sut.uiState.value.spendingSats)

        balanceState.value = BalanceState(totalLightningSats = 71_000uL)
        advanceUntilIdle()

        assertEquals(71_000uL, sut.uiState.value.spendingSats)
        assertEquals(21_000uL, sut.uiState.value.spark?.balanceSats)
    }

    @Test
    fun `channel funds show while spark is unreachable`() = test {
        sparkState.value = SparkState(isSupported = true, hasStartFailed = true)
        balanceState.value = BalanceState(totalLightningSats = 50_000uL)
        val sut = createViewModel()
        advanceUntilIdle()

        assertEquals(SpendingStatus.UNREACHABLE, sut.uiState.value.status)
        assertEquals(50_000uL, sut.uiState.value.spendingSats)
    }

    @Test
    fun `an unread spark an earlier exit keeps listed has no balance and can be retried`() = test {
        val earlier = SparkExitEarlierAddress(
            address = "bcrt1qearlier",
            path = "m/84'/1'/7797'/0/0",
            kind = SparkExitEarlierAddress.Kind.KEPT_CHANGE,
            sats = 294uL,
            atMillis = 0L,
        )
        exitState.value = SparkExitState(earlierAddresses = listOf(earlier))
        sparkState.value = SparkState(isSupported = true, hasStartFailed = true)
        val sut = createViewModel()
        advanceUntilIdle()

        assertEquals(SpendingStatus.LISTED, sut.uiState.value.status)
        assertNull(assertNotNull(sut.uiState.value.spark).balanceSats, "an unknown balance reads as 0")
        assertTrue(sut.uiState.value.isSparkUnreachable)
        sut.onPullToRefresh()
        advanceUntilIdle()
        verify(sparkRepo).retryStart()

        sparkState.value = SparkState(isSupported = true, isReady = true, hasReadState = true)
        advanceUntilIdle()

        assertEquals(0uL, sut.uiState.value.spark?.balanceSats)
        assertFalse(sut.uiState.value.isSparkUnreachable)

        sparkState.value = SparkState(isSupported = false)
        advanceUntilIdle()

        assertNull(sut.uiState.value.sparkHealth, "a build without spark connects or is offline")
        assertFalse(sut.uiState.value.isSparkUnreachable, "offered a retry that cannot help")
    }

    private fun createViewModel() = SpendingSettingsViewModel(
        context = mock<Context>(),
        bgDispatcher = testDispatcher,
        lightningRepo = lightningRepo,
        logsRepo = mock<LogsRepo>(),
        sparkRepo = sparkRepo,
        sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn exitState },
        healthRepo = mock<HealthRepo> { on { healthState } doReturn this@SpendingSettingsViewModelTest.healthState },
        walletRepo = mock<WalletRepo> { on { balanceState } doReturn this@SpendingSettingsViewModelTest.balanceState },
    )
}
