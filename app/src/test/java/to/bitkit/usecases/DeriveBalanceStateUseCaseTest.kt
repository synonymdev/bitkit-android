package to.bitkit.usecases

import breez_sdk_spark.RecoveryTxKind
import com.synonym.bitkitcore.FeeRates
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BalanceSource
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransferType
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkExitFixtures
import to.bitkit.repositories.SparkExitRecord
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.services.FetchedFeeRates
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.idleSparkRepo
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeriveBalanceStateUseCaseTest : BaseUnitTest() {

    private val lightningRepo: LightningRepo = mock()
    private val transferRepo: TransferRepo = mock()
    private val settingsStore: SettingsStore = mock()
    private val hwWalletRepo: HwWalletRepo = mock()
    private val sparkRepo: SparkRepo = idleSparkRepo()
    private val sparkExitState = MutableStateFlow(SparkExitState())
    private val sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn sparkExitState }

    private lateinit var sut: DeriveBalanceStateUseCase

    @Before
    fun setUp() {
        runBlocking {
            whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
            whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
            whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
            whenever(hwWalletRepo.wallets).thenReturn(MutableStateFlow(persistentListOf()))
            whenever { lightningRepo.listSpendableOutputs() }.thenReturn(Result.success(emptyList()))
            whenever { lightningRepo.getChannelFundableBalance() }.thenReturn(0uL)
            whenever { lightningRepo.walletKnowsTransaction(any()) }.thenReturn(true)
            whenever(transferRepo.isCloseReplaced(any())).thenReturn(false)
            whenever(transferRepo.resolveChannelIdForTransfer(any(), any())).thenAnswer { invocation ->
                val transfer = invocation.getArgument<TransferEntity>(0)
                transfer.channelId
            }
            whenever { lightningRepo.fetchFeeRates() }.thenReturn(fetchedRates(mid = 2u))
            whenever {
                lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
            }.thenReturn(Result.success(1000uL))
        }
        sut = DeriveBalanceStateUseCase(
            bgDispatcher = testDispatcher,
            lightningRepo = lightningRepo,
            transferRepo = transferRepo,
            settingsStore = settingsStore,
            hwWalletRepo = hwWalletRepo,
            sparkRepo = sparkRepo,
            sparkExitRepo = sparkExitRepo,
        )
    }

    @Test
    fun `should add Spark balance to spending and pending deposits to transfer`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isReady = true, balanceSats = 30_000uL, pendingDepositSats = 20_000uL)),
        )

        val balanceState = sut().getOrThrow()

        assertEquals(80_000uL, balanceState.totalLightningSats)
        // Spark keeps 0.25% of a send as its fee, so the most it can send leaves room for it.
        assertEquals(29_925uL, balanceState.maxSendLightningSats)
        assertEquals(20_000uL, balanceState.balanceInTransferToSpending)
        assertEquals(30_000uL, balanceState.sparkBalanceSats)
        assertEquals(20_000uL, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `should count a spark exit's value still on its way and spark's value outside it`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isReady = true, balanceSats = 130_000uL, isExiting = true)),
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

        val balanceState = sut().getOrThrow()

        assertEquals(105_000uL, balanceState.balanceInTransferToSavings)
        // Lightning's 50,000 plus the 30,000 Spark holds beyond the exit's leaves.
        assertEquals(80_000uL, balanceState.totalLightningSats)
        assertEquals(null, balanceState.sparkBalanceSats)
        assertEquals(null, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `spending keeps what stays on spark once the exit's published leaves left its balance`() = test {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        // The hosted-regtest run: 14,167 sats stay on Spark, the exit's 100,000 sats of leaves are published.
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isReady = true, balanceSats = 14_167uL, isExiting = true)),
        )
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record().copy(leafTotalSats = 100_000uL, outsideSats = 14_167uL),
            sparkBalanceSats = 14_167uL,
        )

        val balanceState = sut().getOrThrow()

        assertEquals(64_167uL, balanceState.totalLightningSats)
        assertEquals(null, balanceState.sparkBalanceSats)
        assertEquals(null, balanceState.sparkPendingDepositSats)
    }

    @Test
    fun `should subtract estimated fee from channelFundableBalance`() = test {
        val fundableBalance = 75_000uL
        val fee = 2_000uL
        val balance = BalanceDetails(
            totalOnchainBalanceSats = 100_000u,
            spendableOnchainBalanceSats = 0u,
            totalAnchorChannelsReserveSats = 10_000u,
            totalLightningBalanceSats = 50_000u,
            lightningBalances = emptyList(),
            pendingBalancesFromChannelClosures = emptyList(),
        )
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(fundableBalance)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        whenever {
            lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        }.thenReturn(Result.success(fee))

        val result = sut()

        assertTrue(result.isSuccess)
        assertEquals(fundableBalance - fee, result.getOrThrow().channelFundableBalance)
    }

    @Test
    fun `should use fallback fee for channelFundableBalance when fee estimation fails`() = test {
        val fundableBalance = 100_000uL
        val expectedFallback = (fundableBalance.toDouble() * DeriveBalanceStateUseCase.FALLBACK_FEE_PERCENT).toULong()
        val balance = BalanceDetails(
            totalOnchainBalanceSats = 100_000u,
            spendableOnchainBalanceSats = 0u,
            totalAnchorChannelsReserveSats = 10_000u,
            totalLightningBalanceSats = 50_000u,
            lightningBalances = emptyList(),
            pendingBalancesFromChannelClosures = emptyList(),
        )
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(fundableBalance)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        whenever {
            lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        }.thenReturn(Result.failure(Exception("Fee estimation failed")))

        val result = sut()

        assertTrue(result.isSuccess)
        assertEquals(fundableBalance - expectedFallback, result.getOrThrow().channelFundableBalance)
    }

    @Test
    fun `should return zero channelFundableBalance when fundable balance is zero`() = test {
        val balance = BalanceDetails(
            totalOnchainBalanceSats = 100_000u,
            spendableOnchainBalanceSats = 0u,
            totalAnchorChannelsReserveSats = 10_000u,
            totalLightningBalanceSats = 50_000u,
            lightningBalances = emptyList(),
            pendingBalancesFromChannelClosures = emptyList(),
        )
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(0uL)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))

        val result = sut()

        assertTrue(result.isSuccess)
        assertEquals(0uL, result.getOrThrow().channelFundableBalance)
    }

    @Test
    fun `should calculate manual channel transfer to spending using channel balance`() = test {
        val channelId = "manual-channel-id"
        val amountSats = 30_000uL
        val channelBalance = newChannelBalance(channelId, amountSats)

        val balance = newBalanceDetails().copy(lightningBalances = listOf(channelBalance))
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))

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

        val result = sut()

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
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))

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

        val result = sut()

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
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))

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

        val result = sut()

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

        val result = sut()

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
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))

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

        val result = sut()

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
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))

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

        val result = sut()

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
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        val transfer = newTransferEntity(type = TransferType.COOP_CLOSE, amountSats = 99_724L, channelId = channelId)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))
        whenever(transferRepo.isCloseReplaced(channelId)).thenReturn(true)

        val balanceState = sut().getOrThrow()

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
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        val transfer = newTransferEntity(type = TransferType.COOP_CLOSE, amountSats = 99_724L, channelId = channelId)
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))

        val balanceState = sut().getOrThrow()

        assertEquals(claimSats, balanceState.balanceInTransferToSavings)
        assertEquals(0uL, balanceState.totalLightningSats)
    }

    @Test
    fun `should keep a force close's sweep in transfer until the wallet holds its transaction`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = emptyList())

        val balanceState = sut().getOrThrow()

        assertEquals(19_056uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should not count a force close's sweep in transfer once the wallet holds its transaction`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("SWEEP-TXID"))

        val balanceState = sut().getOrThrow()

        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should count the sweep of a close with no transfer before it is broadcast`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 18_774u)
        givenSweeps(listOf(sweep), walletTxids = null, isTracked = false)

        val balanceState = sut().getOrThrow()

        assertEquals(18_774uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should not count a dust sweep in transfer`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 300u)
        givenSweeps(listOf(sweep), walletTxids = emptyList())

        val balanceState = sut().getOrThrow()

        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should read balances again after the payments so a sweep synced in between counts once`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("sweep-txid"))
        val beforeSync = newBalanceDetails().copy(pendingBalancesFromChannelClosures = listOf(newSweep()))
        val afterSync = beforeSync.copy(totalOnchainBalanceSats = 118_945u)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(beforeSync), Result.success(afterSync))

        val balanceState = sut().getOrThrow()

        assertEquals(118_945uL, balanceState.totalOnchainSats)
        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should read balances again when a wallet sync lands between the reads`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("sweep-txid"))
        val beforeSync = newBalanceDetails().copy(pendingBalancesFromChannelClosures = listOf(newSweep()))
        val afterSync = beforeSync.copy(totalOnchainBalanceSats = 118_945u)
        whenever(lightningRepo.getBalancesAsync())
            .thenReturn(Result.success(beforeSync), Result.success(beforeSync), Result.success(afterSync))
        val synced = lightningRepo.listPaymentsOrNull()
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(emptyList(), synced, synced)

        val balanceState = sut().getOrThrow()

        assertEquals(118_945uL, balanceState.totalOnchainSats)
        assertEquals(0uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should fail when the wallet's payments change on every read`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = listOf("sweep-txid"))
        val synced = lightningRepo.listPaymentsOrNull()
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(emptyList(), synced, emptyList(), synced)

        val result = sut()

        assertTrue(result.isFailure)
    }

    @Test
    fun `should keep a spark exit's payment in transfer until the update that shows it in savings`() = test {
        givenArrivingExit()
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("other")))
        val unsynced = sut().getOrThrow()
        assertEquals(90_000uL, unsynced.balanceInTransferToSavings)

        // The sync ends while the payments are listed, as listing waits for it.
        val beforeSync = lightningRepo.getBalancesAsync().getOrThrow()
        val afterSync = beforeSync.copy(totalOnchainBalanceSats = beforeSync.totalOnchainBalanceSats + 90_000uL)
        var isSynced = false
        whenever(lightningRepo.getBalancesAsync()).doSuspendableAnswer {
            Result.success(if (isSynced) afterSync else beforeSync)
        }
        whenever(lightningRepo.listPaymentsOrNull()).thenAnswer {
            isSynced = true
            listOf(newOnchainPayment("SWEEP"))
        }
        val synced = sut().getOrThrow()

        assertEquals(0uL, synced.balanceInTransferToSavings)
        assertEquals(unsynced.totalOnchainSats + 90_000uL, synced.totalOnchainSats)
    }

    @Test
    fun `should count a running spark exit's payment once before the exit sees it confirm`() = test {
        givenSentSweep()
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("other")))
        assertEquals(90_000uL, sut().getOrThrow().balanceInTransferToSavings)

        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("sweep")))

        assertEquals(0uL, sut().getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count a spark exit's payment in transfer again while the mempool dropped it`() = test {
        givenSentSweep()
        whenever(sparkExitRepo.noteSavings(any())).thenAnswer {
            sparkExitState.value = sparkExitState.value.withHeld(it.getArgument(0))
        }
        // The wallet keeps listing it.
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("sweep")))
        assertEquals(0uL, sut().getOrThrow().balanceInTransferToSavings)

        whenever(lightningRepo.walletKnowsTransaction("sweep")).thenReturn(false)
        assertEquals(90_000uL, sut().getOrThrow().balanceInTransferToSavings)

        whenever(lightningRepo.walletKnowsTransaction("sweep")).thenReturn(true)
        assertEquals(0uL, sut().getOrThrow().balanceInTransferToSavings, "It was sent again")
    }

    @Test
    fun `should fail rather than count a spark exit twice while the payments can't be read`() = test {
        givenArrivingExit()
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(null)

        assertTrue(sut().isFailure)
        verify(sparkExitRepo, never()).noteSavings(any())
    }

    @Test
    fun `should count a spark exit's payment once when it confirms after the payments were listed`() = test {
        givenArrivingExit()
        val payments = listOf(newOnchainPayment("sweep"), newOnchainPayment("coop"))
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(payments)
        whenever(sparkExitRepo.noteSavings(any())).thenAnswer {
            val record = requireNotNull(sparkExitState.value.record)
            sparkExitState.value = SparkExitState(
                record = record.copy(earlierReceivedSats = record.earlierReceivedSats + ("coop" to 30_000uL)),
                savingsTxids = setOf("sweep"),
            )
        }

        assertEquals(0uL, sut().getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count a spark exit's first payment once when it confirms while the balance is worked out`() = test {
        givenArrivingExit()
        val paid = requireNotNull(sparkExitState.value.record)
            .copy(phase = SparkExitRecord.Phase.Running, expectedSats = 90_000uL)
        val unpaid = SparkExitState(record = paid.copy(earlierReceivedSats = emptyMap()))
        sparkExitState.value = unpaid
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("sweep")))
        whenever(lightningRepo.getChannels()).thenAnswer {
            if (sparkExitState.value == unpaid) sparkExitState.value = SparkExitState(record = paid)
            emptyList<ChannelDetails>()
        }

        assertEquals(0uL, sut().getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count what a spark exit has on its way when a second one replaces it meanwhile`() = test {
        givenArrivingExit()
        val first = requireNotNull(sparkExitState.value.record)
        val second = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .copy(transferId = "exit-2", expectedSats = 50_000uL, earlierExitSats = first.earlierReceivedSats)
        val transfers = MutableStateFlow(emptyList<TransferEntity>())
        whenever(transferRepo.activeTransfers).thenReturn(transfers)
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(newOnchainPayment("other")))
        whenever(lightningRepo.getChannels()).thenAnswer {
            sparkExitState.value = sparkExitState.value.copy(record = second)
            transfers.value = listOf(
                newTransferEntity(type = TransferType.SPARK_EXIT, amountSats = 50_000L).copy(id = "exit-2"),
            )
            emptyList<ChannelDetails>()
        }

        assertEquals(140_000uL, sut().getOrThrow().balanceInTransferToSavings)
    }

    @Test
    fun `should count a dust sweep while a new address type is staged`() = test {
        val sweep = PendingSweepBalance.PendingBroadcast(channelId = "force-closed", amountSatoshis = 300u)
        givenSweeps(listOf(sweep), walletTxids = emptyList())
        whenever(lightningRepo.isChangingAddressType()).thenReturn(true)

        val balanceState = sut().getOrThrow()

        assertEquals(300uL, balanceState.balanceInTransferToSavings)
    }

    @Test
    fun `should fail when the wallet's payments cannot be read for a broadcast sweep`() = test {
        givenSweeps(listOf(newSweep()), walletTxids = null)

        val result = sut()

        assertTrue(result.isFailure)
    }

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
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))

        val newChannel = mock<ChannelDetails> {
            on { channelId } doReturn newChannelId
            on { isChannelReady } doReturn true
        }

        whenever(lightningRepo.getChannels()).thenReturn(listOf(newChannel))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))

        val result = sut()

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
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))

        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))

        val result = sut()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(amountSats, balanceState.totalLightningSats)
    }

    @Test
    fun `should calculate zero max send onchain when spendable balance is zero`() = test {
        val balance = newBalanceDetails().copy(totalOnchainBalanceSats = 50_000u)
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        val result = sut()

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

        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever {
            lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        }.thenReturn(Result.success(feeAmount))

        val result = sut()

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

        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever {
            lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        }.thenReturn(Result.failure(Exception("Fee estimation failed")))

        val result = sut()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(expectedMaxSend, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should return zero max send when fee exceeds spendable balance`() = test {
        val spendableAmount = 100_000uL
        val excessiveFee = 150_000uL // Fee exceeds balance

        val balance = newBalanceDetails().copy(spendableOnchainBalanceSats = spendableAmount)

        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever {
            lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        }.thenReturn(Result.success(excessiveFee))

        val result = sut()

        assertTrue(result.isSuccess)
        val balanceState = result.getOrThrow()
        assertEquals(0u, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should ask the fee service once for both savings limits`() = test {
        stubSavings()
        stubFeeAtRate()

        val balanceState = sut().getOrThrow()

        assertEquals(90_000uL - 200uL, balanceState.channelFundableBalance)
        assertEquals(80_000uL - 200uL, balanceState.maxSendOnchainSats)
        verify(lightningRepo, times(1)).fetchFeeRates()

        // The next read of the balance goes by new ones.
        whenever { lightningRepo.fetchFeeRates() }.thenReturn(fetchedRates(mid = 3u))
        assertEquals(80_000uL - 300uL, sut().getOrThrow().maxSendOnchainSats)
    }

    @Test
    fun `should ask the fee service again for the second savings limit when the first got saved rates`() = test {
        stubSavings()
        stubFeeAtRate()
        whenever { lightningRepo.fetchFeeRates() }
            .thenReturn(fetchedRates(mid = 9u, isFresh = false), fetchedRates(mid = 2u))

        val balanceState = sut().getOrThrow()

        assertEquals(90_000uL - 900uL, balanceState.channelFundableBalance)
        assertEquals(80_000uL - 200uL, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should use the fallback fee only for the savings limit that got no fee rates`() = test {
        stubSavings()
        stubFeeAtRate()
        whenever { lightningRepo.fetchFeeRates() }
            .thenReturn(Result.failure(Exception("No fee rates")), fetchedRates(mid = 2u))

        val balanceState = sut().getOrThrow()

        assertEquals(90_000uL - 9_000uL, balanceState.channelFundableBalance)
        assertEquals(80_000uL - 200uL, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should use the fallback fee only for the savings limit whose estimate failed`() = test {
        stubSavings()
        whenever { lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull()) }
            .thenReturn(Result.failure(Exception("Fee estimation failed")), Result.success(200uL))

        val balanceState = sut().getOrThrow()

        assertEquals(90_000uL - 9_000uL, balanceState.channelFundableBalance)
        assertEquals(80_000uL - 200uL, balanceState.maxSendOnchainSats)
    }

    @Test
    fun `should ask for no fee rates when the default speed has its own`() = test {
        stubSavings()
        val speed = TransactionSpeed.Custom(4u)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(defaultTransactionSpeed = speed)))
        whenever { lightningRepo.estimateSendAllFee(anyOrNull(), eq(speed), anyOrNull()) }
            .thenReturn(Result.success(400uL))

        assertEquals(80_000uL - 400uL, sut().getOrThrow().maxSendOnchainSats)
        verify(lightningRepo, never()).fetchFeeRates()
    }

    private suspend fun stubSavings() {
        val balance = newBalanceDetails().copy(spendableOnchainBalanceSats = 80_000uL)
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever { lightningRepo.getChannelFundableBalance() }.thenReturn(90_000uL)
    }

    // 100 vbytes at the rate of the default speed.
    private fun stubFeeAtRate() {
        whenever { lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            Result.success(it.getArgument<FeeRates>(2).mid.toULong() * 100uL)
        }
    }

    private fun fetchedRates(mid: UInt, isFresh: Boolean = true) =
        Result.success(FetchedFeeRates(FeeRates(fast = 20u, mid = mid, slow = 1u), isFresh))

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
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balance))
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

        val result = sut()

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

    private suspend fun newBalanceDetails() = BalanceDetails(
        totalOnchainBalanceSats = 100_000u,
        spendableOnchainBalanceSats = 0u,
        totalAnchorChannelsReserveSats = 10_000u,
        totalLightningBalanceSats = 50_000u,
        lightningBalances = emptyList(),
        pendingBalancesFromChannelClosures = emptyList(),
    ).also {
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(it))
    }

    private suspend fun givenSweeps(
        sweeps: List<PendingSweepBalance>,
        walletTxids: List<String>?,
        isTracked: Boolean = true,
    ) {
        val balance = newBalanceDetails().copy(pendingBalancesFromChannelClosures = sweeps)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(Result.success(balance))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        val transfer = newTransferEntity(TransferType.FORCE_CLOSE, amountSats = 19_056L, channelId = "force-closed")
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(if (isTracked) listOf(transfer) else emptyList()))
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(walletTxids?.map(::newOnchainPayment))
    }

    private fun newOnchainPayment(txid: String) = PaymentDetails(
        id = txid,
        kind = PaymentKind.Onchain(txid = txid, status = ConfirmationStatus.Unconfirmed),
        amountMsat = 18_945_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.INBOUND,
        status = PaymentStatus.PENDING,
        latestUpdateTimestamp = 0uL,
    )

    /** An ended exit whose confirmed sweep of 90,000 sats the wallet may not hold yet. */
    private suspend fun givenArrivingExit() {
        newBalanceDetails()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        val transfer = newTransferEntity(type = TransferType.SPARK_EXIT, amountSats = 120_000L).copy(id = "exit-1")
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(listOf(transfer)))
        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record(SparkExitRecord.Phase.Done)
                .copy(transferId = "exit-1", earlierReceivedSats = mapOf("sweep" to 90_000uL)),
        )
        whenever(sparkExitRepo.noteSavings(any())).thenAnswer {
            val held = it.getArgument<Set<String>>(0)
            sparkExitState.value = sparkExitState.value.copy(savingsTxids = held)
        }
    }

    /** A running exit whose sweep of 90,000 sats went out and isn't confirmed. */
    private suspend fun givenSentSweep() {
        givenArrivingExit()
        val script = "0014751e76e8199196d454941c45d1b3a323f1433bd6"
        val sweep = SparkExitFixtures.tx("sweep", kind = RecoveryTxKind.SWEEP).copy(
            txHex = "0200000001" + "11".repeat(32) + "0000000000ffffffff" +
                "01905f01000000000016" + script + "00000000",
        )
        // A node took it, then refused it when it was sent again.
        val sent = SparkExitRecord.BroadcastAttempt(1, "sweep", 2, 1, 1L, "rejected", isAccepted = false)
        sparkExitState.value = SparkExitState(
            record = SparkExitFixtures.record(SparkExitRecord.Phase.Running).copy(
                transferId = "exit-1",
                destination = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080",
                expectedSats = 90_000uL,
                generation = 1,
                recovery = SparkExitFixtures.recovery(listOf(sweep)),
                broadcastLog = listOf(sent),
            ),
        )
    }

    private fun newSweep() = PendingSweepBalance.BroadcastAwaitingConfirmation(
        channelId = "force-closed",
        latestBroadcastHeight = 800_000u,
        latestSpendingTxid = "sweep-txid",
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
