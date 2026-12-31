package to.bitkit.usecases

import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.models.BalanceState
import to.bitkit.models.CloseToSavings
import to.bitkit.models.SparkExitToSavings
import to.bitkit.models.TransferType
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainReadinessState
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainUnavailableCause
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkExitFixtures
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.idleSparkRepo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeriveBalanceStateUseCaseTest : BaseUnitTest() {

    private val lightningRepo: LightningRepo = mock()
    private val transferRepo: TransferRepo = mock()
    private val settingsStore: SettingsStore = mock()
    private val hwWalletRepo: HwWalletRepo = mock()
    private val sparkRepo: SparkRepo = idleSparkRepo()
    private val sparkExitState = MutableStateFlow(SparkExitState())
    private val sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn sparkExitState }

    private val cache = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cache }
    private val onchainReadiness = OnchainReadiness()

    private lateinit var sut: DeriveBalanceStateUseCase

    @Before
    fun setUp() {
        onchainReadiness.update { OnchainReadinessState() }
        runBlocking {
            whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
            givenSavings()
            whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
            whenever(hwWalletRepo.wallets).thenReturn(MutableStateFlow(persistentListOf()))
            givenQuote(Result.success(0uL))
        }
        sut = DeriveBalanceStateUseCase(
            bgDispatcher = testDispatcher,
            lightningRepo = lightningRepo,
            transferRepo = transferRepo,
            settingsStore = settingsStore,
            hwWalletRepo = hwWalletRepo,
            sparkRepo = sparkRepo,
            sparkExitRepo = sparkExitRepo,
            cacheStore = cacheStore,
            onchainReadiness = onchainReadiness,
        )
    }

    @Test
    fun `savings show the saved balance until the wallet synced once`() = test {
        cache.value = AppCacheData(balance = BalanceState(totalOnchainSats = 77_000uL))
        val own = derive().getOrThrow().totalOnchainSats

        onchainReadiness.update { it.copy(syncedOnce = false) }
        assertEquals(77_000uL, derive().getOrThrow().totalOnchainSats)

        val closed = OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER)
        onchainReadiness.update { it.copy(syncedOnce = true, phase = closed) }
        assertEquals(77_000uL, derive().getOrThrow().totalOnchainSats)

        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.Ready) }
        assertEquals(own, derive().getOrThrow().totalOnchainSats)
        assertTrue(own != 77_000uL)
    }

    @Test
    fun `savings that cannot be read show the saved balance and nothing to send, beside Spark's balance`() = test {
        givenSpark(balanceSats = 50_000uL)
        whenever { lightningRepo.getSavingsReading() }.thenReturn(null)
        cache.value = AppCacheData(balance = BalanceState(totalOnchainSats = 77_000uL))

        val balance = derive().getOrThrow()

        assertEquals(77_000uL, balance.totalOnchainSats)
        assertEquals(0uL, balance.maxSendOnchainSats)
        assertEquals(50_000uL, balance.totalLightningSats)

        cache.value = AppCacheData()
        assertEquals(0uL, derive().getOrThrow().totalOnchainSats)
    }

    @Test
    fun `a restored wallet without a saved balance shows what is found so far`() = test {
        val own = derive().getOrThrow().totalOnchainSats

        onchainReadiness.update { it.copy(syncedOnce = false) }

        assertEquals(own, derive().getOrThrow().totalOnchainSats)
    }

    @Test
    fun `should show Spark balance as spending and pending deposits to transfer`() = test {
        givenSpark(balanceSats = 30_000uL, pendingDepositSats = 20_000uL)

        val balanceState = derive().getOrThrow()

        assertEquals(30_000uL, balanceState.totalLightningSats)
        // Spark keeps 0.25% of a send as its fee, so the most it can send leaves room for it.
        assertEquals(29_925uL, balanceState.maxSendLightningSats)
        assertEquals(20_000uL, balanceState.balanceInTransferToSpending)
        assertEquals(30_000uL, balanceState.sparkSpendingSats)
        assertEquals(20_000uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `should count a spark exit's value still on its way and spark's value outside it`() = test {
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(
                SparkState(
                    isSupported = true,
                    isReady = true,
                    hasReadState = true,
                    balanceSats = 130_000uL,
                    isExiting = true,
                ),
            ),
        )
        val transfer = newTransferEntity(type = TransferType.SPARK_EXIT, amountSats = 120_000L).copy(id = "exit-1")
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))
        // Expects 120,000 back, 20,000 of it the first fee funding, of which 5,000 reached the address so far.
        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record().copy(
                transferId = "exit-1",
                expectedSats = 120_000uL,
                leafTotalSats = 100_000uL,
            ),
            fundingSeenSats = 5_000uL,
            sparkBalanceSats = 130_000uL,
        )

        val balanceState = derive().getOrThrow()

        assertEquals(105_000uL, balanceState.balanceInTransferToSavings)
        // The 30,000 Spark holds beyond the exit's leaves.
        assertEquals(30_000uL, balanceState.totalLightningSats)
        assertEquals(30_000uL, balanceState.sparkSpendingSats)
        assertEquals(0uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `spending keeps what stays on spark once the exit's published leaves left its balance`() = test {
        // The hosted-regtest run: 14,167 sats stay on Spark, the exit's 100,000 sats of leaves are published.
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(
                SparkState(
                    isSupported = true,
                    isReady = true,
                    hasReadState = true,
                    balanceSats = 14_167uL,
                    isExiting = true,
                ),
            ),
        )
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record().copy(leafTotalSats = 100_000uL, outsideSats = 14_167uL),
            sparkBalanceSats = 14_167uL,
        )

        val balanceState = derive().getOrThrow()

        assertEquals(14_167uL, balanceState.totalLightningSats)
        assertEquals(14_167uL, balanceState.sparkSpendingSats)
        assertEquals(0uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `transfers of channels count nowhere, whatever their type`() = test {
        givenSpark(balanceSats = 10_000uL)
        val channelTypes = TransferType.entries.filter { it != TransferType.SPARK_EXIT }
        givenTransfers(*channelTypes.map { newTransferEntity(it, 40_000L).copy(id = it.name) }.toTypedArray())

        val balance = derive(BalanceState(sparkSpendingSats = 10_000uL)).getOrThrow()

        assertEquals(0uL, balance.balanceInTransferToSavings)
        assertEquals(0uL, balance.balanceInTransferToSpending)
        assertEquals(110_000uL, balance.totalSats)
    }

    @Test
    fun `the closes an earlier version saved stay to mark transfers, and count nowhere`() = test {
        givenSpark(balanceSats = 0uL)
        val closes = listOf(CloseToSavings("channel", "sweep-txid"))

        val balance = derive(BalanceState(closesToSavings = closes)).getOrThrow()

        assertEquals(closes, balance.closesToSavings)
        assertEquals(0uL, balance.balanceInTransferToSavings)
    }

    // region before Spark's first reading

    @Test
    fun `the number an earlier version saved is shown until Spark is read, over several starts`() = test {
        givenSpark(balanceSats = 0uL, hasReadState = false)
        var saved = BalanceState(
            totalLightningSats = 60_000uL,
            maxSendLightningSats = 45_000uL,
            balanceInTransferToSpending = 7_000uL,
        )

        repeat(3) {
            saved = derive(saved).getOrThrow()
            assertEquals(60_000uL, saved.totalLightningSats)
            assertEquals(7_000uL, saved.balanceInTransferToSpending)
            assertTrue(saved.isSpendingGuessed)
        }

        givenSpark(balanceSats = 12_000uL)
        val read = derive(saved).getOrThrow()
        assertEquals(12_000uL, read.totalLightningSats)
        assertEquals(0uL, read.balanceInTransferToSpending)
        assertFalse(read.isSpendingGuessed)
    }

    @Test
    fun `nothing can be sent from the number an earlier version saved`() = test {
        givenSpark(balanceSats = 0uL, hasReadState = false)
        val saved = BalanceState(totalLightningSats = 60_000uL, maxSendLightningSats = 45_000uL)

        val balance = derive(saved).getOrThrow()

        assertEquals(60_000uL, balance.totalLightningSats)
        assertEquals(0uL, balance.maxSendLightningSats)
    }

    @Test
    fun `the saved number drops once Spark gave no answer online, and does not come back`() = test {
        val saved = BalanceState(totalLightningSats = 60_000uL, balanceInTransferToSpending = 7_000uL)
        givenSpark(balanceSats = 0uL, hasReadState = false, hasFailedOnline = true)

        val dropped = derive(saved).getOrThrow()

        assertEquals(0uL, dropped.totalLightningSats)
        assertEquals(0uL, dropped.balanceInTransferToSpending)
        assertTrue(dropped.isSpendingGuessed)

        givenSpark(balanceSats = 0uL, hasReadState = false)
        assertEquals(0uL, derive(dropped).getOrThrow().totalLightningSats)
    }

    @Test
    fun `without Spark on the phone the saved number is gone`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = false)))

        val balance = derive(BalanceState(totalLightningSats = 60_000uL)).getOrThrow()

        assertEquals(0uL, balance.totalLightningSats)
        assertFalse(balance.isSpendingGuessed)
    }

    @Test
    fun `Spark's own saved number stays while Spark is away, also after a failed start`() = test {
        val saved = BalanceState(
            totalLightningSats = 40_000uL,
            sparkSpendingSats = 40_000uL,
            maxSendLightningSats = 39_900uL,
        )
        for (hasFailedOnline in listOf(false, true)) {
            givenSpark(balanceSats = 0uL, hasReadState = false, hasFailedOnline = hasFailedOnline)
            val balance = derive(saved).getOrThrow()
            assertEquals(40_000uL, balance.totalLightningSats)
            assertEquals(39_900uL, balance.maxSendLightningSats)
        }

        givenSpark(balanceSats = 0uL)
        assertEquals(0uL, derive(saved).getOrThrow().totalLightningSats)
    }

    // endregion

    @Test
    fun `the exit's money is the saved number only until its record is loaded`() = test {
        givenTransfers(newTransferEntity(TransferType.SPARK_EXIT, 120_000L).copy(id = "exit-1"))
        val saved = BalanceState(
            sparkSpendingSats = 0uL,
            sparkExitToSavings = SparkExitToSavings("exit-1", 30_000uL),
        )
        assertEquals(30_000uL, sut(saved).getOrThrow().balanceInTransferToSavings)

        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record().copy(
                transferId = "exit-1",
                expectedSats = 120_000uL,
                leafTotalSats = 100_000uL,
            ),
            fundingSeenSats = 5_000uL,
            sparkBalanceSats = 130_000uL,
        )
        assertEquals(105_000uL, sut(saved).getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should calculate zero max send onchain when spendable balance is zero`() = test {
        givenSavings(totalSats = 50_000uL)

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(0u, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should calculate max send onchain with successful fee estimation`() = test {
        val spendableAmount = 100_000uL
        val feeAmount = 2_000uL
        val expectedMaxSend = spendableAmount - feeAmount // 98_000

        givenSavings(spendableSats = spendableAmount)
        givenQuote(Result.success(expectedMaxSend))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(expectedMaxSend, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should calculate fallback max send onchain when fee estimation fails`() = test {
        val spendableAmount = 100_000uL
        val expectedFallback = (spendableAmount.toDouble() * DeriveBalanceStateUseCase.FALLBACK_FEE_PERCENT).toULong()
        val expectedMaxSend = spendableAmount - expectedFallback

        givenSavings(spendableSats = spendableAmount)
        givenQuote(Result.failure(Exception("Fee estimation failed")))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(expectedMaxSend, balanceState.maxSendOnchainSats)
        // An entered amount can be all that is spendable, and only the maximum is off
        assertEquals(spendableAmount, balanceState.onchainAmountCapSats)
        assertFalse(balanceState.isMaxOnchainKnown)

        givenQuote(Result.success(expectedMaxSend))
        val quoted = derive().getOrThrow()
        assertEquals(expectedMaxSend, quoted.onchainAmountCapSats)
        assertTrue(quoted.isMaxOnchainKnown)
    }

    @Test
    fun `a silent spark counts the larger of the saved and the kept deposits, never both`() = test {
        val saved = BalanceState(
            sparkSpendingSats = 5_000uL,
            sparkPendingDepositSats = 10_000uL,
        )

        // The app ended between the broadcast and the next balance, so only the kept deposits have the new one
        givenSpark(balanceSats = 0uL, pendingDepositSats = 30_000uL, hasReadState = false)
        val afterDeposit = derive(saved).getOrThrow()
        assertEquals(30_000uL, afterDeposit.balanceInTransferToSpending)
        assertEquals(5_000uL, afterDeposit.totalLightningSats)

        givenSpark(balanceSats = 0uL, pendingDepositSats = 4_000uL, hasReadState = false)
        assertEquals(10_000uL, derive(saved).getOrThrow().balanceInTransferToSpending)
    }

    private suspend fun derive(previous: BalanceState? = null) = sut(previous)

    private fun givenSavings(totalSats: ULong = 100_000uL, spendableSats: ULong = 0uL) {
        whenever { lightningRepo.getSavingsReading() }.thenReturn(OnchainBalance(totalSats, spendableSats))
    }

    private fun givenQuote(maximumSats: Result<ULong>) {
        val quote = maximumSats.map { OnchainSendAllQuote(500uL, it, leftOutInputs = 0u, leftOutSats = 0uL) }
        whenever {
            lightningRepo.quoteMaxSend(anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any())
        }.thenReturn(quote)
    }

    private fun givenTransfers(vararg transfers: TransferEntity) {
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers.toList()))
    }

    private fun givenSpark(
        balanceSats: ULong,
        pendingDepositSats: ULong = 0uL,
        hasReadState: Boolean = true,
        hasFailedOnline: Boolean = false,
    ) {
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(
                SparkState(
                    isSupported = true,
                    isReady = hasReadState,
                    hasReadState = hasReadState,
                    hasFailedOnline = hasFailedOnline,
                    balanceSats = balanceSats,
                    pendingDepositSats = pendingDepositSats,
                ),
            ),
        )
    }

    private fun newTransferEntity(
        type: TransferType,
        amountSats: Long,
    ) = TransferEntity(
        id = "test-transfer-${System.currentTimeMillis()}",
        type = type,
        amountSats = amountSats,
        isSettled = false,
        createdAt = System.currentTimeMillis(),
    )
}
