package to.bitkit.usecases

import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BalanceSource
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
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
import to.bitkit.repositories.LightningState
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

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

    private var node: BalanceDetails? = null

    private lateinit var sut: DeriveBalanceStateUseCase

    @Before
    fun setUp() {
        onchainReadiness.update { OnchainReadinessState() }
        runBlocking {
            whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
            whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
            whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
            whenever(hwWalletRepo.wallets).thenReturn(MutableStateFlow(persistentListOf()))
            whenever { lightningRepo.listSpendableOutputs() }.thenReturn(Result.success(emptyList()))
            whenever(transferRepo.isCloseReplaced(any())).thenReturn(false)
            whenever(transferRepo.resolveChannelIdForTransfer(any(), any())).thenAnswer { invocation ->
                val transfer = invocation.getArgument<TransferEntity>(0)
                transfer.channelId
            }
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
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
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
    fun `savings that cannot be read show the saved balance and nothing to send, beside the node's balances`() = test {
        val node = newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever { lightningRepo.getSavingsReading() }.thenReturn(null)
        cache.value = AppCacheData(balance = BalanceState(totalOnchainSats = 77_000uL))

        val balance = derive().getOrThrow()

        assertEquals(77_000uL, balance.totalOnchainSats)
        assertEquals(0uL, balance.maxSendOnchainSats)
        assertEquals(node.totalLightningBalanceSats, balance.totalLightningSats)

        cache.value = AppCacheData()
        assertEquals(0uL, derive().getOrThrow().totalOnchainSats)
    }

    @Test
    fun `a restored wallet without a saved balance shows what is found so far`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        val own = derive().getOrThrow().totalOnchainSats

        onchainReadiness.update { it.copy(syncedOnce = false) }

        assertEquals(own, derive().getOrThrow().totalOnchainSats)
    }

    @Test
    fun `should add Spark balance to spending and pending deposits to transfer`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(
                SparkState(
                    isSupported = true,
                    isReady = true,
                    hasReadState = true,
                    balanceSats = 30_000uL,
                    pendingDepositSats = 20_000uL,
                ),
            ),
        )

        val balanceState = derive().getOrThrow()

        assertEquals(80_000uL, balanceState.totalLightningSats)
        // Spark keeps 0.25% of a send as its fee, so the most it can send leaves room for it.
        assertEquals(29_925uL, balanceState.maxSendLightningSats)
        assertEquals(20_000uL, balanceState.balanceInTransferToSpending)
        assertEquals(30_000uL, balanceState.sparkSpendingSats)
        assertEquals(50_000uL, balanceState.nodeSpendingSats)
        assertEquals(20_000uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `should count a spark exit's value still on its way and spark's value outside it`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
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
        // Lightning's 50,000 plus the 30,000 Spark holds beyond the exit's leaves.
        assertEquals(80_000uL, balanceState.totalLightningSats)
        assertEquals(30_000uL, balanceState.sparkSpendingSats)
        assertEquals(0uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `spending keeps what stays on spark once the exit's published leaves left its balance`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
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

        assertEquals(64_167uL, balanceState.totalLightningSats)
        assertEquals(14_167uL, balanceState.sparkSpendingSats)
        assertEquals(0uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `should calculate manual channel transfer to spending using channel balance`() = test {
        val channelId = "manual-channel-id"
        val amountSats = 30_000uL
        val channelBalance = newChannelBalance(channelId, amountSats)

        val balance = newBalanceDetails().copy(lightningBalances = listOf(channelBalance))
        givenNode(balance)

        val channel = mock<ChannelDetails> {
            on { this.channelId } doReturn channelId
            on { isChannelReady } doReturn false
        }

        val transfers = listOf(
            newTransferEntity(
                type = TransferType.MANUAL_SETUP,
                amountSats = amountSats.toLong(),
                channelId = channelId,
                lspOrderId = null
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(listOf(channel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.balanceInTransferToSpending)
        assertEquals(
            balance.totalOnchainBalanceSats,
            balanceState.totalOnchainSats,
            "Onchain balance unchanged - funding tx already spent UTXO"
        )
        assertEquals(
            balance.totalLightningBalanceSats - amountSats,
            balanceState.totalLightningSats,
            "Lightning balance reduced - pending channel not ready"
        )
        assertEquals(150_000uL, balanceState.totalSats)
    }

    @Test
    fun `should move LSP order transfer to pending channel once LDK reports the balance`() = test {
        val channelId = "lsp-pending-channel-id"
        val amountSats = 50_000uL
        val channelBalance = newChannelBalance(channelId, amountSats)
        val balance = newBalanceDetails().copy(
            lightningBalances = listOf(channelBalance),
            totalLightningBalanceSats = amountSats,
        )
        givenNode(balance)

        val channel = mock<ChannelDetails> {
            on { this.channelId } doReturn channelId
            on { isChannelReady } doReturn false
        }
        val transfers = listOf(
            newTransferEntity(
                type = TransferType.TO_SPENDING,
                amountSats = amountSats.toLong(),
                channelId = null,
                lspOrderId = "lsp-order-id",
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(listOf(channel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))
        whenever(transferRepo.resolveChannelIdForTransfer(any(), any())).thenReturn(channelId)

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.balanceInTransferToSpending)
        assertEquals(
            0uL,
            balanceState.totalLightningSats,
            "Lightning balance reduced while the discovered LSP channel is still pending"
        )
        assertEquals(150_000uL, balanceState.totalSats)
    }

    @Test
    fun `should not double count LSP transfer when pending channel resolves before order refresh`() = test {
        val channelId = "lsp-pending-channel-id"
        val fundingTxId = "funding-tx-id"
        val amountSats = 50_000uL
        val channelBalance = newChannelBalance(channelId, amountSats)
        val balance = newBalanceDetails().copy(
            lightningBalances = listOf(channelBalance),
            totalLightningBalanceSats = amountSats,
        )
        givenNode(balance)

        val channel = mock<ChannelDetails> {
            on { this.channelId } doReturn channelId
            on { isChannelReady } doReturn false
            on { fundingTxo } doReturn OutPoint(txid = fundingTxId, vout = 0u)
        }
        val transfers = listOf(
            newTransferEntity(
                type = TransferType.TO_SPENDING,
                amountSats = amountSats.toLong(),
                channelId = null,
                fundingTxId = fundingTxId,
                lspOrderId = "lsp-order-id",
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(listOf(channel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))
        whenever(transferRepo.resolveChannelIdForTransfer(any(), any())).thenAnswer { invocation ->
            val transfer = invocation.getArgument<TransferEntity>(0)
            val channels = invocation.getArgument<List<ChannelDetails>>(1)
            channels.find { it.fundingTxo?.txid == transfer.fundingTxId }?.channelId
        }

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.balanceInTransferToSpending)
        assertEquals(0uL, balanceState.totalLightningSats)
        assertEquals(150_000uL, balanceState.totalSats)
    }

    @Test
    fun `should not count manual channel as pending when ready`() = test {
        newBalanceDetails()
        val channelId = "ready-channel-id"
        val channel = mock<ChannelDetails> {
            on { this.channelId } doReturn channelId
            on { isChannelReady } doReturn true
        }

        val transfers = listOf(
            newTransferEntity(
                type = TransferType.MANUAL_SETUP,
                amountSats = 30_000L,
                channelId = channelId,
                lspOrderId = null
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(listOf(channel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(0uL, balanceState.balanceInTransferToSpending)
    }

    @Test
    fun `should count closing channel balance for transfer to savings`() = test {
        val channelId = "closing-channel-id"
        val amountSats = 40_000uL
        val closingChannelBalance = newClosingChannelBalance(channelId, amountSats)

        val balance = newBalanceDetails().copy(lightningBalances = listOf(closingChannelBalance))
        givenNode(balance)

        val transfers = listOf(
            newTransferEntity(
                type = TransferType.FORCE_CLOSE,
                amountSats = amountSats.toLong(),
                channelId = channelId,
                lspOrderId = null
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))
        whenever { transferRepo.resolveChannelIdForTransfer(any(), any()) }.thenReturn(channelId)

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.balanceInTransferToSavings)
        assertEquals(
            balance.totalOnchainBalanceSats,
            balanceState.totalOnchainSats,
            "Onchain balance unchanged - closing balance not yet confirmed/swept"
        )
        assertEquals(
            balance.totalLightningBalanceSats - amountSats,
            balanceState.totalLightningSats,
            "Lightning balance reduced - channel closing balance"
        )
    }

    @Test
    fun `should subtract coop close balance from lightning without showing transfer in progress`() = test {
        val channelId = "closing-channel-id"
        val amountSats = 40_000uL
        val closingChannelBalance = newClosingChannelBalance(channelId, amountSats)

        val balance = newBalanceDetails().copy(
            lightningBalances = listOf(closingChannelBalance),
            totalLightningBalanceSats = amountSats,
        )
        givenNode(balance)

        val transfers = listOf(
            newTransferEntity(
                type = TransferType.COOP_CLOSE,
                amountSats = amountSats.toLong(),
                channelId = channelId,
                lspOrderId = null
            )
        )

        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))
        whenever { transferRepo.resolveChannelIdForTransfer(any(), any()) }.thenReturn(channelId)

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(0uL, balanceState.balanceInTransferToSavings, "No transfer in progress for coop close")
        assertEquals(
            0uL,
            balanceState.totalLightningSats,
            "Lightning balance reduced - coop close balance subtracted"
        )
    }

    @Test
    fun `should keep a force close's claim in transfer when it replaced the coop close`() = test {
        // The regtest run: the force commitment replaced the 99,724-sat coop close and leaves 99,056 sats to claim.
        val channelId = "closing-channel-id"
        val claimSats = 99_056uL
        val balance = newBalanceDetails().copy(
            totalOnchainBalanceSats = 299_844uL,
            lightningBalances = listOf(newChannelBalance(channelId, claimSats)),
            totalLightningBalanceSats = claimSats,
        )
        givenNode(balance)
        val transfer = newTransferEntity(type = TransferType.COOP_CLOSE, amountSats = 99_724L, channelId = channelId)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))
        whenever(transferRepo.isCloseReplaced(channelId)).thenReturn(true)

        val balanceState = derive().getOrThrow()

        assertEquals(claimSats, balanceState.balanceInTransferToSavings)
        assertEquals(0uL, balanceState.totalLightningSats)
        assertEquals(299_844uL + claimSats, balanceState.totalSats)
    }

    @Test
    fun `should keep a confirmed force close's claim in transfer under a coop close transfer`() = test {
        // The wallet never saw the coop close, so no receipt marks it replaced; LDK's source does.
        val channelId = "closing-channel-id"
        val claimSats = 99_056uL
        val claim = newClosingChannelBalance(channelId, claimSats, BalanceSource.COUNTERPARTY_FORCE_CLOSED)
        val balance = newBalanceDetails().copy(lightningBalances = listOf(claim), totalLightningBalanceSats = claimSats)
        givenNode(balance)
        val transfer = newTransferEntity(type = TransferType.COOP_CLOSE, amountSats = 99_724L, channelId = channelId)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))

        val balanceState = derive().getOrThrow()

        assertEquals(claimSats, balanceState.balanceInTransferToSavings)
        assertEquals(0uL, balanceState.totalLightningSats)
    }

    @Test
    fun `should keep a force close's sweep in transfer until the wallet holds its transaction`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = emptyList())

        val balanceState = derive().getOrThrow()

        assertEquals(19_056uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should not count a force close's sweep in transfer once the wallet holds its transaction`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("sweep-txid"))

        val balanceState = derive().getOrThrow()

        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `before the first sync a sweep is in the total an earlier version saved, and not in transfer too`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = null)
        onchainReadiness.update { it.copy(syncedOnce = false) }
        val saved = BalanceState(totalOnchainSats = 77_000uL)
        cache.value = AppCacheData(balance = saved)

        val balance = derive(saved).getOrThrow()

        assertEquals(77_000uL, balance.totalOnchainSats)
        assertEquals(0uL, balance.balanceInTransferToSavings)
        // What it says of the sweep stays until the wallet has a list, which then decides
        assertEquals(0uL, derive(balance).getOrThrow().balanceInTransferToSavings)
        onchainReadiness.update { it.copy(syncedOnce = true) }
        whenever(lightningRepo.walletTxids()).thenReturn(emptySet())
        assertEquals(19_056uL, derive(balance).getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `before the first sync a sweep the saved total does not have is in transfer`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = null)
        onchainReadiness.update { it.copy(syncedOnce = false) }

        // A restored wallet has no saved total
        assertEquals(19_056uL, derive(BalanceState()).getOrThrow().balanceInTransferToSavings)

        // This version names the closes it saved, and this sweep is none of them
        val saved = BalanceState(totalOnchainSats = 77_000uL, closesToSavings = emptyList())
        cache.value = AppCacheData(balance = saved)
        assertEquals(19_056uL, derive(saved).getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count the sweep of a close with no transfer before it is broadcast`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 18_774u)
        givenSweeps(listOf(sweep), walletTxids = null, isTracked = false)

        val balanceState = derive().getOrThrow()

        assertEquals(18_774uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should not count a dust sweep in transfer`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 300u)
        givenSweeps(listOf(sweep), walletTxids = emptyList())

        val balanceState = derive().getOrThrow()

        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `a balance that changed while the payments were read is read with them again, so a sweep counts once`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("sweep-txid"))
        val beforeSync = newBalanceDetails().copy(pendingBalancesFromChannelClosures = listOf(newSweep()))
        val afterSync = beforeSync.copy(totalOnchainBalanceSats = 118_945u)
        givenNode(beforeSync)
        whenever { lightningRepo.getSavingsReading() }
            .thenReturn(beforeSync.toSavings(), afterSync.toSavings(), afterSync.toSavings())
        whenever(lightningRepo.walletTxids()).thenReturn(emptySet(), setOf("sweep-txid"))

        val balanceState = derive().getOrThrow()

        assertEquals(118_945uL, balanceState.totalOnchainSats)
        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `a balance that changes on every read is not given, and the next refresh reads again`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = emptyList())
        var sats = 100_000uL
        whenever { lightningRepo.getSavingsReading() }.thenAnswer { OnchainBalance(sats++, 0uL) }
        assertIs<BalanceNotSteady>(derive().exceptionOrNull())

        whenever { lightningRepo.getSavingsReading() }.thenReturn(OnchainBalance(sats, 0uL))
        assertEquals(sats, derive().getOrThrow().totalOnchainSats)
    }

    @Test
    fun `the payments are read for a sweep only, and once for the readings of one refresh`() = test {
        onchainReadiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(100)) }
        newBalanceDetails()
        derive().getOrThrow()
        verify(lightningRepo, never()).walletTxids()

        givenSweeps(listOf(newSweep()), walletTxids = emptyList())
        val withNode = derive().getOrThrow()
        sut(withNode).getOrThrow()
        derive(withNode).getOrThrow()
        verify(lightningRepo, times(1)).walletTxids()

        onchainReadiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(200)) }
        whenever(lightningRepo.walletTxids()).thenReturn(setOf("sweep-txid"))
        assertEquals(0uL, sut(withNode).getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count a dust sweep while a new address type is staged`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 300u)
        givenSweeps(listOf(sweep), walletTxids = emptyList())
        whenever(lightningRepo.isChangingAddressType()).thenReturn(true)

        val balanceState = derive().getOrThrow()

        assertEquals(300uL, balanceState.balanceInTransferToSavings)
    }

    // region without the node

    @Test
    fun `a node that starts changes no total, and what it told stays while it is away`() = test {
        val claim = newClosingChannelBalance("closing", 40_000uL, BalanceSource.COUNTERPARTY_FORCE_CLOSED)
        givenNode(
            newBalanceDetails().copy(
                totalLightningBalanceSats = 90_000u,
                lightningBalances = listOf(claim),
                pendingBalancesFromChannelClosures = listOf(newSweep()),
            ),
        )
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        givenTransfers(
            newTransferEntity(TransferType.FORCE_CLOSE, 40_000L, channelId = "closing").copy(id = "close"),
            newTransferEntity(TransferType.FORCE_CLOSE, 19_056L, channelId = "force-closed").copy(id = "sweep"),
        )
        whenever(lightningRepo.walletTxids()).thenReturn(emptySet())
        val withNode = derive().getOrThrow()
        assertEquals(59_056uL, withNode.balanceInTransferToSavings)
        assertEquals(50_000uL, withNode.totalLightningSats)

        val without = sut(withNode).getOrThrow()

        assertEquals(withNode.copy(hardwareWallets = without.hardwareWallets), without)
    }

    @Test
    fun `with the node away a saved sweep leaves once the wallet lists it, and not while its list is unknown`() =
        test {
            givenSweeps(listOf(newSweep()), walletTxids = emptyList())
            val saved = derive().getOrThrow()

            // Each sync has the list read again
            onchainReadiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(100)) }
            whenever(lightningRepo.walletTxids()).thenReturn(null)
            assertEquals(19_056uL, sut(saved).getOrThrow().balanceInTransferToSavings)

            onchainReadiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(200)) }
            whenever(lightningRepo.walletTxids()).thenReturn(setOf("sweep-txid"))
            val listed = sut(saved).getOrThrow()
            assertEquals(0uL, listed.balanceInTransferToSavings)

            // It was listed once, so savings have it, whatever is known now
            onchainReadiness.update { it.copy(lastSyncAt = Instant.fromEpochSeconds(300)) }
            whenever(lightningRepo.walletTxids()).thenReturn(null)
            assertEquals(0uL, sut(listed).getOrThrow().balanceInTransferToSavings)
            assertEquals(0uL, derive(listed).getOrThrow().balanceInTransferToSavings)
        }

    @Test
    fun `a saved close whose transfer ended is left out, one without a transfer stays`() = test {
        val close = CloseToSavings("channel", txid = null, sats = 7_000uL, transferId = "ended")
        val byPeer = CloseToSavings("other", txid = "peer-sweep", sats = 500uL)
        val saved = BalanceState(nodeSpendingSats = 0uL, closesToSavings = listOf(close, byPeer))

        assertEquals(500uL, sut(saved).getOrThrow().balanceInTransferToSavings)

        whenever(lightningRepo.walletTxids()).thenReturn(setOf("peer-sweep"))
        assertEquals(0uL, sut(saved).getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `after the update the open transfers stand in for the closes nobody saved`() = test {
        givenTransfers(
            newTransferEntity(TransferType.FORCE_CLOSE, 40_000L, channelId = "closing").copy(id = "close"),
            newTransferEntity(TransferType.COOP_CLOSE, 9_000L, channelId = "coop").copy(id = "coop"),
        )

        val balance = sut(BalanceState(totalLightningSats = 10_000uL)).getOrThrow()

        assertEquals(40_000uL, balance.balanceInTransferToSavings)
        assertNull(balance.closesToSavings)
    }

    @Test
    fun `spending follows Spark while the node is away`() = test {
        val saved = BalanceState(
            totalLightningSats = 60_000uL,
            nodeSpendingSats = 50_000uL,
            nodePendingSats = 5_000uL,
            sparkSpendingSats = 10_000uL,
            sparkPendingDepositSats = 0uL,
        )
        givenSpark(balanceSats = 30_000uL, pendingDepositSats = 20_000uL)

        val balance = sut(saved).getOrThrow()

        assertEquals(80_000uL, balance.totalLightningSats)
        assertEquals(25_000uL, balance.balanceInTransferToSpending)
        assertEquals(30_000uL, balance.sparkSpendingSats)
        // The channels say nothing, so a payment goes over Spark
        assertEquals(29_925uL, balance.maxSendLightningSats)
    }

    @Test
    fun `a Spark that did not answer yet shows its saved share, and 0 only when it said so`() = test {
        val saved = BalanceState(
            totalLightningSats = 60_000uL,
            nodeSpendingSats = 50_000uL,
            sparkSpendingSats = 10_000uL,
        )
        givenSpark(balanceSats = 0uL, hasReadState = false)
        assertEquals(60_000uL, sut(saved).getOrThrow().totalLightningSats)

        givenSpark(balanceSats = 0uL)
        assertEquals(50_000uL, sut(saved).getOrThrow().totalLightningSats)
    }

    @Test
    fun `the split of an older version's number is a guess that keeps the number`() = test {
        val withShare = BalanceState(totalLightningSats = 60_000uL, sparkBalanceSats = 10_000uL)
        givenSpark(balanceSats = 0uL, hasReadState = false)
        for (saved in listOf(withShare, withShare.copy(sparkBalanceSats = null))) {
            val balance = sut(saved).getOrThrow()
            assertEquals(60_000uL, balance.totalLightningSats)
            assertTrue(balance.isSpendingSplitGuessed)
            assertNull(balance.sparkSpendingSats)
            // Again from what was shown: the same number
            assertEquals(60_000uL, sut(balance).getOrThrow().totalLightningSats)
        }

        // Both told their share
        givenSpark(balanceSats = 12_000uL)
        givenNode(newBalanceDetails())
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        val known = derive(withShare).getOrThrow()
        assertEquals(62_000uL, known.totalLightningSats)
        assertFalse(known.isSpendingSplitGuessed)
    }

    @Test
    fun `the exit's money is the saved number only until its record is loaded`() = test {
        givenTransfers(newTransferEntity(TransferType.SPARK_EXIT, 120_000L).copy(id = "exit-1"))
        val saved = BalanceState(
            nodeSpendingSats = 0uL,
            closesToSavings = emptyList(),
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

    // endregion

    @Test
    fun `should subtract lingering coop close claimable from lightning while keeping new channel balance`() = test {
        val closedChannelId = "closed-channel-id"
        val newChannelId = "new-channel-id"
        val closedChannelSats = 1_531_123uL
        val newChannelSats = 62_158uL
        val lingeringClosingBalance = newClosingChannelBalance(closedChannelId, closedChannelSats)
        val newChannelBalance = newChannelBalance(newChannelId, newChannelSats)

        val balance = newBalanceDetails().copy(
            totalOnchainBalanceSats = closedChannelSats,
            totalLightningBalanceSats = 1_593_281uL,
            lightningBalances = listOf(lingeringClosingBalance, newChannelBalance),
        )
        givenNode(balance)

        val newChannel = mock<ChannelDetails> {
            on { channelId } doReturn newChannelId
            on { isChannelReady } doReturn true
        }

        whenever(lightningRepo.getChannels()).thenReturn(listOf(newChannel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(closedChannelSats, balanceState.totalOnchainSats)
        assertEquals(newChannelSats, balanceState.totalLightningSats)
        assertEquals(0uL, balanceState.balanceInTransferToSavings)
        assertEquals(0uL, balanceState.balanceInTransferToSpending)
    }

    @Test
    fun `should keep non coop close claimable in lightning`() = test {
        val channelId = "force-closed-channel-id"
        val amountSats = 40_000uL
        val closingChannelBalance = newClosingChannelBalance(
            id = channelId,
            sats = amountSats,
            source = BalanceSource.COUNTERPARTY_FORCE_CLOSED,
        )

        val balance = newBalanceDetails().copy(
            lightningBalances = listOf(closingChannelBalance),
            totalLightningBalanceSats = amountSats,
        )
        givenNode(balance)

        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.totalLightningSats)
    }

    @Test
    fun `should calculate zero max send onchain when spendable balance is zero`() = test {
        val balance = newBalanceDetails().copy(totalOnchainBalanceSats = 50_000u)
        givenNode(balance)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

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

        val balance = newBalanceDetails().copy(spendableOnchainBalanceSats = spendableAmount)

        givenNode(balance)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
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

        val balance = newBalanceDetails().copy(spendableOnchainBalanceSats = spendableAmount)

        givenNode(balance)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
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
            nodeSpendingSats = 0uL,
            nodePendingSats = 0uL,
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

    @Test
    fun `should count both spending and savings transfers correctly`() = test {
        val toSpending = 30_000uL
        val toSavings = 20_000uL
        val spendingChannelId = "spending-channel-id"
        val savingsChannelId = "savings-channel-id"
        val balance = newBalanceDetails().copy(
            totalLightningBalanceSats = 50_000u,
            lightningBalances = listOf(
                newChannelBalance(spendingChannelId, toSpending),
                newClosingChannelBalance(savingsChannelId, toSavings)
            ),
        )
        givenNode(balance)
        val spendingChannel = mock<ChannelDetails> {
            on { channelId } doReturn spendingChannelId
            on { isChannelReady } doReturn false
        }
        val transfers = listOf(
            newTransferEntity(
                type = TransferType.MANUAL_SETUP,
                amountSats = toSpending.toLong(),
                channelId = spendingChannelId,
                lspOrderId = null
            ),
            newTransferEntity(
                type = TransferType.FORCE_CLOSE,
                amountSats = toSavings.toLong(),
                channelId = savingsChannelId,
                lspOrderId = null
            )
        )
        whenever(lightningRepo.getChannels()).thenReturn(listOf(spendingChannel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(transfers))
        whenever { transferRepo.resolveChannelIdForTransfer(any(), any()) }.thenAnswer { invocation ->
            val transfer = invocation.getArgument<TransferEntity>(0)
            transfer.channelId
        }

        val result = derive()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(toSpending, balanceState.balanceInTransferToSpending)
        assertEquals(toSavings, balanceState.balanceInTransferToSavings)
        assertEquals(
            balance.totalOnchainBalanceSats,
            balanceState.totalOnchainSats,
            "Onchain unchanged - closing balance not yet confirmed/swept, manual channel already reflected"
        )
        assertEquals(
            balance.totalLightningBalanceSats - toSpending - toSavings,
            balanceState.totalLightningSats,
            "Lightning reduced by manual channel (30k) + transfer to savings (20k)"
        )
        assertEquals(150_000uL, balanceState.totalSats)
    }

    private suspend fun derive(previous: BalanceState? = null) = sut(previous, node)

    private fun BalanceDetails.toSavings() = OnchainBalance(totalOnchainBalanceSats, spendableOnchainBalanceSats)

    /** What the node tells, and savings of the same size. */
    private fun givenNode(balance: BalanceDetails) {
        node = balance
        whenever { lightningRepo.getSavingsReading() }.thenReturn(balance.toSavings())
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

    private fun givenSpark(balanceSats: ULong, pendingDepositSats: ULong = 0uL, hasReadState: Boolean = true) {
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(
                SparkState(
                    isSupported = true,
                    isReady = hasReadState,
                    hasReadState = hasReadState,
                    balanceSats = balanceSats,
                    pendingDepositSats = pendingDepositSats,
                ),
            ),
        )
    }

    private suspend fun newBalanceDetails() = BalanceDetails(
        totalOnchainBalanceSats = 100_000u,
        spendableOnchainBalanceSats = 0u,
        totalAnchorChannelsReserveSats = 10_000u,
        totalLightningBalanceSats = 50_000u,
        lightningBalances = emptyList(),
        pendingBalancesFromChannelClosures = emptyList(),
    ).also(::givenNode)

    private suspend fun givenSweeps(
        sweeps: List<PendingSweepBalance>,
        walletTxids: List<String>?,
        isTracked: Boolean = true,
    ) {
        val balance = newBalanceDetails().copy(pendingBalancesFromChannelClosures = sweeps)
        givenNode(balance)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        val transfer = newTransferEntity(TransferType.FORCE_CLOSE, amountSats = 19_056L, channelId = "force-closed")
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(if (isTracked) listOf(transfer) else emptyList()))
        whenever(lightningRepo.walletTxids()).thenReturn(walletTxids?.toSet())
    }

    private fun newSweep() = PendingSweepBalance.BroadcastAwaitingConfirmation(
        channelId = "force-closed",
        latestBroadcastHeight = 800_000u,
        latestSpendingTxid = "SWEEP-TXID",
        amountSatoshis = 19_056u,
    )

    private fun newChannelBalance(id: String, sats: ULong = 30000u) = LightningBalance.ClaimableOnChannelClose(
        channelId = id,
        counterpartyNodeId = "node-id",
        amountSatoshis = sats,
        transactionFeeSatoshis = 0u,
        outboundPaymentHtlcRoundedMsat = 0u,
        outboundForwardedHtlcRoundedMsat = 0u,
        inboundClaimingHtlcRoundedMsat = 0u,
        inboundHtlcRoundedMsat = 0u,
    )

    private fun newClosingChannelBalance(
        id: String,
        sats: ULong,
        source: BalanceSource = BalanceSource.COOP_CLOSE,
    ) = LightningBalance.ClaimableAwaitingConfirmations(
        channelId = id,
        counterpartyNodeId = "node-id",
        amountSatoshis = sats,
        confirmationHeight = 344u,
        source = source,
    )

    private fun newTransferEntity(
        type: TransferType,
        amountSats: Long,
        channelId: String? = null,
        fundingTxId: String? = null,
        lspOrderId: String? = null,
        txTotalSats: Long? = null,
        preTransferOnchainSats: Long? = null,
    ) = TransferEntity(
        id = "test-transfer-${System.currentTimeMillis()}",
        type = type,
        amountSats = amountSats,
        channelId = channelId,
        fundingTxId = fundingTxId,
        lspOrderId = lspOrderId,
        isSettled = false,
        createdAt = System.currentTimeMillis(),
        txTotalSats = txTotalSats,
        preTransferOnchainSats = preTransferOnchainSats,
    )
}
