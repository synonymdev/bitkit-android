package to.bitkit.ui.screens.wallets

import android.content.Context
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.UsdtPreference
import to.bitkit.data.WidgetsData
import to.bitkit.env.Env
import to.bitkit.models.ActivityBannerType
import to.bitkit.models.BalanceState
import to.bitkit.models.HwWallet
import to.bitkit.models.Suggestion
import to.bitkit.models.TransportType
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.SuggestionsRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WidgetsRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest : BaseUnitTest() {

    private val context = mock<Context>()
    private val walletRepo = mock<WalletRepo>()
    private val widgetsRepo = mock<WidgetsRepo>()
    private val currencyRepo = mock<CurrencyRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val transferRepo = mock<TransferRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val suggestionsRepo = mock<SuggestionsRepo>()
    private val usdtRepo = mock<UsdtRepo>()
    private val usdtState = MutableStateFlow(UsdtWalletState())

    private lateinit var hardwareWallets: MutableStateFlow<ImmutableList<HwWallet>>
    private lateinit var suggestions: MutableStateFlow<List<Suggestion>>

    @Before
    fun setUp() {
        hardwareWallets = MutableStateFlow(persistentListOf())
        suggestions = MutableStateFlow(emptyList())

        whenever(context.getString(R.string.lightning__transfer_in_progress)).thenReturn("Transfer in progress")
        whenever(walletRepo.balanceState).thenReturn(MutableStateFlow(BalanceState()))
        whenever(widgetsRepo.widgetsDataFlow).thenReturn(MutableStateFlow(WidgetsData()))
        whenever(widgetsRepo.articlesFlow).thenReturn(MutableStateFlow(emptyList()))
        whenever(widgetsRepo.factsFlow).thenReturn(MutableStateFlow(emptyList()))
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(CurrencyState()))
        whenever(settingsStore.data).thenReturn(MutableStateFlow(SettingsData()))
        whenever(transferRepo.activeTransfers).thenReturn(MutableStateFlow(emptyList()))
        whenever(transferRepo.forceCloseRemainingDuration).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.isAuthenticated).thenReturn(MutableStateFlow(false))
        whenever(pubkyRepo.displayName).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.displayImageUri).thenReturn(MutableStateFlow(null))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever {
            activityRepo.getActivities(walletId = null, limit = 1u)
        }.thenReturn(Result.success(emptyList()))
        whenever(hwWalletRepo.wallets).thenReturn(hardwareWallets)
        whenever(suggestionsRepo.suggestionsFlow).thenReturn(suggestions)
        whenever(usdtRepo.state).thenReturn(usdtState)
    }

    @Test
    fun `a channel return without a transfer shows a single Savings banner with no countdown`() = test {
        val balances = MutableStateFlow(BalanceState(totalLightningSats = 40_000uL, showsPendingChannelReturn = true))
        whenever(walletRepo.balanceState).thenReturn(balances)
        whenever(transferRepo.forceCloseRemainingDuration).thenReturn(MutableStateFlow("1 hour"))
        whenever(context.getString(R.string.lightning__transfer_ready_in, "1 hour")).thenReturn("Ready in 1 hour")
        val sut = createViewModel()
        advanceUntilIdle()

        val banner = sut.uiState.value.banners.single()
        assertEquals(ActivityBannerType.SAVINGS, banner.type)
        assertEquals("Transfer in progress", banner.title)

        balances.value = balances.value.copy(showsPendingChannelReturn = false)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.banners.isEmpty())
    }

    @Test
    fun `updates suggestions from repo`() = test {
        suggestions.value = listOf(Suggestion.HARDWARE)
        val sut = createViewModel()

        advanceUntilIdle()

        assertTrue(Suggestion.HARDWARE in sut.uiState.value.suggestions)
    }

    @Test
    fun `updates hardware wallets from repo`() = test {
        val hardwareWallet = hardwareWallet()
        hardwareWallets.value = persistentListOf(hardwareWallet)
        val sut = createViewModel()

        advanceUntilIdle()

        assertTrue(hardwareWallet in sut.uiState.value.hardwareWallets)
    }

    @Test
    fun `hides empty state for hardware wallet balance`() = test {
        hardwareWallets.value = persistentListOf(hardwareWallet(balanceSats = 1uL))
        val sut = createViewModel()

        advanceUntilIdle()

        assertFalse(sut.uiState.value.showEmptyState)
    }

    @Test
    fun `empty state follows the enabled USDT balance`() = test {
        val settings = MutableStateFlow(SettingsData(usdtPreference = UsdtPreference.ENABLED))
        whenever(settingsStore.data).thenReturn(settings)
        val sut = createViewModel()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showEmptyState)

        usdtState.value = UsdtWalletState(balance = 50_000uL)
        advanceUntilIdle()
        assertEquals(!Env.isUsdtEnabled, sut.uiState.value.showEmptyState)

        usdtState.value = UsdtWalletState(cachedBalance = 50_000uL)
        advanceUntilIdle()
        assertEquals(!Env.isUsdtEnabled, sut.uiState.value.showEmptyState)

        usdtState.value = UsdtWalletState(balance = 0uL, cachedBalance = 50_000uL)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showEmptyState)

        usdtState.value = UsdtWalletState(cachedBalance = 50_000uL)
        settings.value = SettingsData(usdtPreference = UsdtPreference.DISABLED)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showEmptyState)
    }

    @Test
    fun `onPullToRefresh refreshes rates and widgets`() = test {
        val sut = createViewModel()

        sut.onPullToRefresh()
        advanceUntilIdle()

        verify(currencyRepo).triggerRefresh()
        verify(widgetsRepo).refreshEnabledWidgets()
    }

    @Test
    fun `onPullToRefresh refreshes widgets while rates refresh is pending`() = test {
        val release = CompletableDeferred<Unit>()
        whenever(currencyRepo.triggerRefresh()).doSuspendableAnswer { release.await() }
        val sut = createViewModel()

        sut.onPullToRefresh()
        advanceUntilIdle()

        verify(widgetsRepo).refreshEnabledWidgets()

        release.complete(Unit)
        advanceUntilIdle()

        verify(currencyRepo).triggerRefresh()
    }

    private fun createViewModel() = HomeViewModel(
        context = context,
        walletRepo = walletRepo,
        widgetsRepo = widgetsRepo,
        currencyRepo = currencyRepo,
        settingsStore = settingsStore,
        transferRepo = transferRepo,
        pubkyRepo = pubkyRepo,
        activityRepo = activityRepo,
        hwWalletRepo = hwWalletRepo,
        suggestionsRepo = suggestionsRepo,
        usdtRepo = usdtRepo,
    )

    private fun hardwareWallet(balanceSats: ULong = 0uL) = HwWallet(
        id = "device-id",
        name = "Trezor",
        model = "Safe 5",
        transportType = TransportType.USB,
        isConnected = true,
        balanceSats = balanceSats,
        activities = persistentListOf(),
    )
}
