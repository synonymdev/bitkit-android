package to.bitkit.repositories

import app.cash.turbine.test
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.BitcoinDisplayUnit
import to.bitkit.models.FxRate
import to.bitkit.models.PrimaryDisplay
import to.bitkit.services.AppForeground
import to.bitkit.services.CurrencyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
class CurrencyRepoTest : BaseUnitTest() {
    private val currencyService = mock<CurrencyService>()
    private val settingsStore = mock<SettingsStore>()
    private val cacheStore = mock<CacheStore>()
    private val clock = mock<Clock>()

    private lateinit var sut: CurrencyRepo

    @Suppress("SpellCheckingInspection")
    private val testRates = listOf(
        FxRate(
            symbol = "BTCUSD",
            lastPrice = "50000.00",
            base = "BTC",
            baseName = "Bitcoin",
            quote = "USD",
            quoteName = "US Dollar",
            currencySymbol = "$",
            currencyFlag = "🇺🇸",
            lastUpdatedAt = System.currentTimeMillis()
        ),
        FxRate(
            symbol = "BTCEUR",
            lastPrice = "45000.00",
            base = "BTC",
            baseName = "Bitcoin",
            quote = "EUR",
            quoteName = "Euro",
            currencySymbol = "€",
            currencyFlag = "🇪🇺",
            lastUpdatedAt = System.currentTimeMillis()
        )
    )

    @Before
    fun setUp() {
        // Set up default mocks
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
    }

    private fun createSut(): CurrencyRepo {
        return CurrencyRepo(
            bgDispatcher = testDispatcher,
            currencyService = currencyService,
            settingsStore = settingsStore,
            cacheStore = cacheStore,
            appForeground = AppForeground().also { it.set(isInFront = true) },
            enablePolling = false,
            clock = clock
        )
    }

    @Test
    fun `initial state should have default values`() = test {
        sut = createSut()

        // Use timeout to prevent hanging
        sut.currencyState.test(timeout = 1000.milliseconds) {
            val initialState = awaitItem()
            assertEquals(emptyList<FxRate>(), initialState.rates)
            assertEquals("USD", initialState.selectedCurrency)
            assertEquals("$", initialState.currencySymbol)
            assertEquals(BitcoinDisplayUnit.MODERN, initialState.displayUnit)
            assertEquals(PrimaryDisplay.BITCOIN, initialState.primaryDisplay)
            assertFalse(initialState.hasStaleData)
            assertNull(initialState.error)
        }
    }

    @Test
    fun `convertSatsToFiat should handle rate properties correctly`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = testRates)))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "USD")))

        sut = createSut()
        val result = sut.convertSatsToFiat(100_000L) // 100k sats = 0.001 BTC

        // Wait for initial state to be set up, then test conversion
        sut.currencyState.take(1).test(timeout = 1000.milliseconds) {
            awaitItem() // Wait for state to be initialized

            assertTrue(result.isSuccess)
            val converted = result.getOrThrow()
            assertEquals(BigDecimal("50.000000000"), converted.value) // 0.001 * 50000
            assertEquals("50.00", converted.formatted)
            assertEquals("$", converted.symbol)
            assertEquals("USD", converted.currency)
            assertEquals("🇺🇸", converted.flag)
            assertEquals(100_000L, converted.sats)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `convertFiatToSats should use correct rate and precision`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = testRates)))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "EUR")))

        sut = createSut()

        sut.currencyState.take(1).test(timeout = 1000.milliseconds) {
            awaitItem() // Wait for state to be initialized

            val result = sut.convertFiatToSats(BigDecimal("45.00")) // 45 EUR / 45000 = 0.001 BTC
            assertTrue(result.isSuccess)
            assertEquals(100_000uL, result.getOrThrow()) // 0.001 BTC in sats
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `convertFiatToSats refuses a zero, negative or out of range result`() = test {
        val usd = testRates.first { it.quote == "USD" }
        val rates = testRates.map { if (it.quote == "EUR") it.copy(lastPrice = "0") else it } +
            usd.copy(quote = "GBP", lastPrice = "-50000")
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = rates)))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "EUR")))

        sut = createSut()

        sut.currencyState.take(1).test(timeout = 1000.milliseconds) {
            awaitItem()

            assertTrue(sut.convertFiatToSats(BigDecimal("45.00"), "EUR").isFailure, "converted at a zero rate")
            assertTrue(sut.convertFiatToSats(BigDecimal("45.00"), "GBP").isFailure, "converted at a negative rate")
            assertTrue(sut.convertFiatToSats(BigDecimal("-45.00"), "USD").isFailure, "wrapped negative sats")
            assertTrue(sut.convertFiatToSats(BigDecimal("1e30"), "USD").isFailure, "wrapped an out of range amount")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `getCurrentRate should match by quote currency`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = testRates)))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "EUR")))

        sut = createSut()
        val rate = sut.getCurrentRate("EUR")

        sut.currencyState.take(1).test(timeout = 1000.milliseconds) {
            awaitItem() // Wait for state to be initialized

            assertEquals(testRates[1], rate)
            assertEquals(45_000.0, rate.rate)
            assertEquals("€", rate.currencySymbol)
            assertEquals("🇪🇺", rate.currencyFlag)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `state should update when settings change`() = test {
        val testSettings = SettingsData(
            selectedCurrency = "EUR",
            displayUnit = BitcoinDisplayUnit.CLASSIC,
            primaryDisplay = PrimaryDisplay.FIAT
        )

        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = testRates)))
        whenever(settingsStore.data).thenReturn(flowOf(testSettings))

        sut = createSut()

        sut.currencyState.test(timeout = 1000.milliseconds) {
            val updatedState = awaitItem()
            assertEquals("EUR", updatedState.selectedCurrency)
            assertEquals("€", updatedState.currencySymbol)
            assertEquals(BitcoinDisplayUnit.CLASSIC, updatedState.displayUnit)
            assertEquals(PrimaryDisplay.FIAT, updatedState.primaryDisplay)
        }
    }

    @Test
    fun `should detect stale data based on lastUpdatedAt`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(cachedRates = testRates)))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "USD")))
        whenever(cacheStore.update(any())).thenReturn(Unit)
        whenever(currencyService.fetchLatestRates())
            .thenReturn(testRates)
            .thenAnswer { throw CurrencyRepoTestError("API error") }

        sut = createSut()
        val now = Clock.System.now()
        whenever(clock.now()).thenReturn(now.minus(11.minutes), now)
        sut.triggerRefresh()

        sut.triggerRefresh()

        sut.currencyState.test(timeout = 2000.milliseconds) {
            val staleState = awaitItem()
            assertTrue(staleState.hasStaleData)
            assertEquals(testRates, staleState.rates)
        }
    }

    @Test
    fun `should not record caller cancellation as refresh error`() = test {
        whenever(cacheStore.update(any())).thenReturn(Unit)
        whenever(clock.now()).thenReturn(Clock.System.now())
        val release = CompletableDeferred<Unit>()
        var isFirstCall = true
        whenever(currencyService.fetchLatestRates()).doSuspendableAnswer {
            if (isFirstCall) {
                isFirstCall = false
                release.await()
            }
            testRates
        }

        sut = createSut()
        val job = launch { sut.triggerRefresh() }
        assertTrue(sut.currencyState.value.isRefreshing)
        job.cancelAndJoin()
        assertFalse(sut.currencyState.value.isRefreshing)

        assertNull(sut.currencyState.value.error)

        sut.triggerRefresh()

        assertNull(sut.currencyState.value.error)
        verify(currencyService, times(2)).fetchLatestRates()
    }

    @Test
    fun `cached rates should preserve completed refresh state`() = test {
        val cacheData = MutableStateFlow(AppCacheData())
        whenever(cacheStore.data).thenReturn(cacheData)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(selectedCurrency = "EUR")))
        val refreshedAt = Clock.System.now()
        whenever(clock.now()).thenReturn(refreshedAt)
        whenever(currencyService.fetchLatestRates()).thenReturn(testRates)
        val collectorRead = CompletableDeferred<Unit>()
        val releaseCollector = CountDownLatch(1)
        var ratesReads = 0
        val refreshedCache = mock<AppCacheData>()
        whenever(refreshedCache.cachedRates).thenAnswer {
            ratesReads++
            if (ratesReads == 2) {
                collectorRead.complete(Unit)
                assertTrue(releaseCollector.await(5, TimeUnit.SECONDS))
            }
            testRates
        }
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            cacheData.update { refreshedCache }
            collectorRead.await()
        }
        sut = CurrencyRepo(
            bgDispatcher = Dispatchers.Default,
            currencyService = currencyService,
            settingsStore = settingsStore,
            cacheStore = cacheStore,
            appForeground = AppForeground().also { it.set(isInFront = true) },
            enablePolling = false,
            clock = clock,
        )

        try {
            withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    sut.currencyState.first { it.selectedCurrency == "EUR" }
                    sut.triggerRefresh()
                    releaseCollector.countDown()
                    sut.currencyState.first { it.rates == testRates }
                }
            }
            assertFalse(sut.currencyState.value.isRefreshing)
            assertEquals(refreshedAt.toEpochMilliseconds(), sut.currencyState.value.lastSuccessfulRefresh)
        } finally {
            releaseCollector.countDown()
        }
    }

    @Test
    fun `switching to fiat needs a rate for the selected currency, switching back does not`() {
        val rated = CurrencyState(rates = testRates.toImmutableList(), selectedCurrency = "EUR")
        assertTrue(rated.canSwitchUnit)
        assertFalse(rated.copy(selectedCurrency = "JPY").canSwitchUnit, "switched to fiat with no rate")
        assertTrue(CurrencyState(primaryDisplay = PrimaryDisplay.FIAT).canSwitchUnit, "kept in fiat with no rate")
        val zeroPrice = testRates.map { it.copy(lastPrice = "0") }.toImmutableList()
        assertFalse(rated.copy(rates = zeroPrice).canSwitchUnit, "switched to fiat with a zero rate")
    }

    @Test
    fun `amounts show in bitcoin while fiat is selected without a usable rate`() {
        val fiat = CurrencyState(
            rates = testRates.toImmutableList(),
            selectedCurrency = "EUR",
            primaryDisplay = PrimaryDisplay.FIAT
        )
        assertEquals(PrimaryDisplay.FIAT, fiat.shownUnit)
        assertEquals(PrimaryDisplay.BITCOIN, fiat.copy(selectedCurrency = "JPY").shownUnit, "blank fiat with no rate")
        val zeroPrice = testRates.map { it.copy(lastPrice = "0") }.toImmutableList()
        assertEquals(PrimaryDisplay.BITCOIN, fiat.copy(rates = zeroPrice).shownUnit, "blank fiat with a zero rate")
        assertEquals(PrimaryDisplay.BITCOIN, fiat.copy(primaryDisplay = PrimaryDisplay.BITCOIN).shownUnit)
        val eur = testRates.first { it.quote == "EUR" }
        val zeroFirst = (listOf(eur.copy(lastPrice = "0")) + testRates).toImmutableList()
        assertEquals(PrimaryDisplay.BITCOIN, fiat.copy(rates = zeroFirst).shownUnit, "fiat from a later ticker")
        val infinite = testRates.map { if (it.quote == "EUR") it.copy(lastPrice = "1e400") else it }.toImmutableList()
        assertEquals(PrimaryDisplay.BITCOIN, fiat.copy(rates = infinite).shownUnit, "fiat at an infinite rate")
    }
}

private class CurrencyRepoTestError(message: String) : AppError(message)
