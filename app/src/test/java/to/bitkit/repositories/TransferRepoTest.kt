package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.FundingTx
import com.synonym.bitkitcore.IBtChannel
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.ext.create
import to.bitkit.models.TransferType
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.services.ActivityService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.idleOnchainEventPump
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class TransferRepoTest : BaseUnitTest() {
    private val onchainEventPump = idleOnchainEventPump()
    private lateinit var sut: TransferRepo

    private val transferDao = mock<TransferDao>()
    private val backupRepo = mock<BackupRepo>()
    private val nodeRecordRepo = mock<NodeRecordRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val activityService = mock<ActivityService>()
    private val coreService = mock<CoreService> {
        on { activity } doReturn activityService
    }
    private val clock = mock<Clock>()

    companion object Fixtures {
        private const val ID_ORDER = "test-order-id"
        private const val ID_CHANNEL = "test-channel-id"
        private const val ID_TRANSFER = "test-transfer-id"
        private const val ID_FUNDING = "test-funding-tx-id"
        private const val ID_PAYMENT = "test-payment-tx-id"
    }

    @Before
    fun setUp() {
        whenever { activityService.closedChannelFundings() }.thenReturn(emptyMap())
        whenever { activityService.getWalletIds() }.thenReturn(emptySet())
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(emptyList()))

        sut = TransferRepo(
            bgDispatcher = testDispatcher,
            blocktankRepo = blocktankRepo,
            coreService = coreService,
            transferDao = transferDao,
            clock = clock,
            onchainEventPump = { onchainEventPump },
            backupRepo = { backupRepo },
            nodeRecordRepo = nodeRecordRepo,
        )
    }

    // MARK: - createTransfer

    @Test
    fun `createTransfer creates TO_SPENDING transfer - LSP flow with lspOrderId, no channelId yet`() = test {
        setupClockNowMock()
        whenever(transferDao.insert(any())).thenReturn(Unit)

        val result = sut.createTransfer(
            type = TransferType.TO_SPENDING,
            amountSats = 50000L,
            channelId = null,
            fundingTxId = null,
            lspOrderId = ID_ORDER,
        )

        assertTrue(result.isSuccess)
        val transferId = result.getOrThrow()
        assertNotNull(transferId)
        verify(transferDao).insert(any())
    }

    @Test
    fun `createTransfer creates COOP_CLOSE transfer`() = test {
        setupClockNowMock()
        whenever(transferDao.insert(any())).thenReturn(Unit)

        val result = sut.createTransfer(
            type = TransferType.COOP_CLOSE,
            amountSats = 75000L,
            channelId = ID_CHANNEL,
            fundingTxId = ID_FUNDING,
            lspOrderId = null,
        )

        assertTrue(result.isSuccess)
        verify(transferDao).insert(any())
    }

    @Test
    fun `createTransfer creates FORCE_CLOSE transfer`() = test {
        setupClockNowMock()
        whenever(transferDao.insert(any())).thenReturn(Unit)

        val result = sut.createTransfer(
            type = TransferType.FORCE_CLOSE,
            amountSats = 75000L,
            channelId = ID_CHANNEL,
            fundingTxId = ID_FUNDING,
            lspOrderId = null,
        )

        assertTrue(result.isSuccess)
        verify(transferDao).insert(any())
    }

    @Test
    fun `createTransfer creates MANUAL_SETUP transfer - channelId and fundingTxId known immediately`() = test {
        setupClockNowMock()
        whenever(transferDao.insert(any())).thenReturn(Unit)

        val result = sut.createTransfer(
            type = TransferType.MANUAL_SETUP,
            amountSats = 100000L,
            channelId = ID_CHANNEL, // Available immediately from ChannelPending event
            fundingTxId = ID_FUNDING, // Available immediately from ChannelPending event
            lspOrderId = null, // No LSP order for manual channels
        )

        assertTrue(result.isSuccess)
        verify(transferDao).insert(any())
    }

    @Test
    fun `createTransfer handles database insertion failure`() = test {
        setupClockNowMock()
        val exception = Exception("Database error")
        whenever(transferDao.insert(any())).thenAnswer { throw exception }

        val result = sut.createTransfer(
            type = TransferType.TO_SPENDING,
            amountSats = 50000L,
        )

        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())
    }

    @Test
    fun `createTransfer generates unique IDs for each transfer`() = test {
        setupClockNowMock()
        val capturedTransfers = mutableListOf<TransferEntity>()
        whenever(transferDao.insert(any())).thenAnswer { invocation ->
            capturedTransfers.add(invocation.getArgument(0))
        }

        val result1 = sut.createTransfer(TransferType.TO_SPENDING, 50000L)
        val result2 = sut.createTransfer(TransferType.TO_SAVINGS, 75000L)

        assertTrue(result1.isSuccess)
        assertTrue(result2.isSuccess)

        val id1 = result1.getOrThrow()
        val id2 = result2.getOrThrow()

        // IDs should be different
        assertTrue(id1 != id2)
    }

    // MARK: - markSettled

    @Test
    fun `markSettled successfully marks transfer as settled`() = test {
        val settledAt = setupClockNowMock()
        whenever(transferDao.markSettled(any(), any())).thenReturn(Unit)

        val result = sut.markSettled(ID_TRANSFER)

        assertTrue(result.isSuccess)
        verify(transferDao).markSettled(eq(ID_TRANSFER), eq(settledAt))
    }

    @Test
    fun `markSettled handles database update failure`() = test {
        setupClockNowMock()
        val exception = Exception("Database error")
        whenever(transferDao.markSettled(any(), any())).thenAnswer { throw exception }

        val result = sut.markSettled(ID_TRANSFER)

        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())
    }

    @Test
    fun `markSettled keeps the transfer record for hardware re-pair recovery`() = test {
        setupClockNowMock()
        whenever(transferDao.markSettled(any(), any())).thenReturn(Unit)

        val result = sut.markSettled(ID_TRANSFER)

        assertTrue(result.isSuccess)
        verify(transferDao).markSettled(eq(ID_TRANSFER), any())
        verify(transferDao, never()).deleteOldSettled(any())
    }

    // MARK: - getChannelIdsByFundingTxId

    @Test
    fun `getChannelIdsByFundingTxId includes settled transfers`() = test {
        whenever(transferDao.getAll()).thenReturn(
            listOf(
                transferEntity(
                    id = ID_TRANSFER,
                    fundingTxId = "funding-tx",
                    channelId = ID_CHANNEL,
                    isSettled = true,
                )
            )
        )

        val result = sut.getChannelIdsByFundingTxId()

        assertEquals(mapOf("funding-tx" to ID_CHANNEL), result.getOrThrow())
    }

    @Test
    fun `getChannelIdsByFundingTxId skips transfers without funding tx id or channel id`() = test {
        whenever(transferDao.getAll()).thenReturn(
            listOf(
                transferEntity(id = "no-funding-tx", fundingTxId = null, channelId = ID_CHANNEL),
                transferEntity(id = "no-channel", fundingTxId = "funding-tx", channelId = null),
                transferEntity(id = ID_TRANSFER, fundingTxId = "kept-tx", channelId = ID_CHANNEL),
            )
        )

        val result = sut.getChannelIdsByFundingTxId()

        assertEquals(mapOf("kept-tx" to ID_CHANNEL), result.getOrThrow())
    }

    @Test
    fun `getChannelIdsByFundingTxId keeps the first entry for duplicated funding tx ids`() = test {
        whenever(transferDao.getAll()).thenReturn(
            listOf(
                transferEntity(id = "first", fundingTxId = "funding-tx", channelId = "channel-1"),
                transferEntity(id = "second", fundingTxId = "funding-tx", channelId = "channel-2"),
            )
        )

        val result = sut.getChannelIdsByFundingTxId()

        assertEquals(mapOf("funding-tx" to "channel-1"), result.getOrThrow())
    }

    @Test
    fun `getChannelIdsByFundingTxId returns failure when dao throws`() = test {
        val exception = AppError("Database error")
        whenever(transferDao.getAll()).thenAnswer { throw exception }

        val result = sut.getChannelIdsByFundingTxId()

        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())
    }

    private fun transferEntity(
        id: String,
        fundingTxId: String?,
        channelId: String?,
        isSettled: Boolean = false,
    ) = TransferEntity(
        id = id,
        type = TransferType.TO_SPENDING,
        amountSats = 50000L,
        channelId = channelId,
        fundingTxId = fundingTxId,
        isSettled = isSettled,
        createdAt = 1000L,
    )

    // MARK: - settling

    @Test
    fun `every transfer of a channel settles whatever is known of it, and a Spark exit does not`() = test {
        val settledAt = setupClockNowMock()
        whenever(blocktankRepo.getOrder(any())).thenReturn(Result.success(null))
        val transfers = TransferType.entries.map { transfer(it) }
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(transfers))

        assertTrue(sut.syncTransferStates().isSuccess)

        TransferType.entries.forEach {
            verify(transferDao, times(if (it == TransferType.SPARK_EXIT) 0 else 1)).markSettled(it.name, settledAt)
        }
    }

    @Test
    fun `the record is written from the open transfers before the first one settles`() = test {
        setupClockNowMock()
        val transfers = listOf(transfer(TransferType.TO_SPENDING), transfer(TransferType.SPARK_EXIT))
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(transfers))

        assertTrue(sut.syncTransferStates().isSuccess)

        inOrder(nodeRecordRepo, transferDao) {
            verifyBlocking(nodeRecordRepo) { recordOrders(listOf(transfers.first())) }
            verifyBlocking(transferDao) { markSettled(eq(TransferType.TO_SPENDING.name), any()) }
        }
        verify(nodeRecordRepo).recordChannels()
    }

    @Test
    fun `nothing settles while the record cannot be written, and the next sync settles`() = test {
        val settledAt = setupClockNowMock()
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer(TransferType.FORCE_CLOSE))))
        whenever { nodeRecordRepo.recordOrders(any()) }.thenThrow(IllegalStateException("store busy"))

        assertTrue(sut.syncTransferStates().isFailure)
        verify(transferDao, never()).markSettled(any(), any())

        reset(nodeRecordRepo)
        assertTrue(sut.syncTransferStates().isSuccess)
        verify(transferDao).markSettled(TransferType.FORCE_CLOSE.name, settledAt)
    }

    @Test
    fun `a restore settles its transfers itself`() = test {
        whenever(backupRepo.isRestoreInProgress()).thenReturn(true)
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer(TransferType.TO_SPENDING))))
        setupClockNowMock()

        assertTrue(sut.syncTransferStates().isSuccess)
        verify(transferDao, never()).markSettled(any(), any())
        verify(nodeRecordRepo, never()).recordChannels()

        assertTrue(sut.settleChannelTransfers().isSuccess)
        verify(transferDao).markSettled(eq(TransferType.TO_SPENDING.name), any())
    }

    @Test
    fun `transfers settle when the closes of channels cannot be marked`() = test {
        setupClockNowMock()
        whenever(onchainEventPump.markChannelCloses()).thenThrow(RuntimeException("store busy"))
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer(TransferType.COOP_CLOSE))))

        assertTrue(sut.syncTransferStates().isSuccess)

        verify(transferDao).markSettled(eq(TransferType.COOP_CLOSE.name), any())
    }

    @Test
    fun `the closes of channels are marked without an open transfer`() = test {
        assertTrue(sut.syncTransferStates().isSuccess)

        verifyBlocking(onchainEventPump) { markChannelCloses() }
    }

    @Test
    fun `the payment of an order is marked with the closed channel it funded`() = test {
        setupClockNowMock()
        val transfer = transfer(TransferType.TO_SPENDING).copy(fundingTxId = ID_PAYMENT, lspOrderId = ID_ORDER)
        val payment = givenPayment()
        val order = orderFundedBy(ID_FUNDING)
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer)))
        whenever(blocktankRepo.getOrder(ID_ORDER)).thenReturn(Result.success(order))
        whenever { activityService.closedChannelFundings() }
            .thenReturn(mapOf(OnchainOutpoint(ID_FUNDING.uppercase(), 1u) to ID_CHANNEL))

        assertTrue(sut.syncTransferStates().isSuccess)

        verify(transferDao).update(transfer.copy(channelId = ID_CHANNEL))
        verify(activityService).update(payment.id, Activity.Onchain(payment.copy(channelId = ID_CHANNEL)))
        verify(transferDao).markSettled(eq(transfer.id), any())
    }

    @Test
    fun `the payment of a manual channel is marked with the channel its transfer names`() = test {
        setupClockNowMock()
        val transfer = transfer(TransferType.MANUAL_SETUP).copy(fundingTxId = ID_PAYMENT, channelId = ID_CHANNEL)
        val payment = givenPayment()
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer)))

        assertTrue(sut.syncTransferStates().isSuccess)

        verify(transferDao, never()).update(any())
        verify(activityService).update(payment.id, Activity.Onchain(payment.copy(channelId = ID_CHANNEL)))
    }

    @Test
    fun `a payment whose channel is not known stays a transfer`() = test {
        setupClockNowMock()
        val transfer = transfer(TransferType.TO_SPENDING).copy(fundingTxId = ID_PAYMENT, lspOrderId = ID_ORDER)
        val payment = givenPayment(isTransfer = false)
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer)))
        whenever(blocktankRepo.getOrder(ID_ORDER)).thenReturn(Result.failure(AppError("no orders")))

        assertTrue(sut.syncTransferStates().isSuccess)

        verify(activityService).update(payment.id, Activity.Onchain(payment.copy(isTransfer = true)))
        verify(transferDao).markSettled(eq(transfer.id), any())
    }

    @Test
    fun `a payment that cannot be marked does not keep its transfer open`() = test {
        setupClockNowMock()
        val transfer = transfer(TransferType.TO_SPENDING).copy(fundingTxId = ID_PAYMENT)
        whenever(transferDao.getActiveTransfers()).thenReturn(flowOf(listOf(transfer)))
        whenever { activityService.getWalletIds() }.thenThrow(IllegalStateException("store busy"))

        assertTrue(sut.syncTransferStates().isSuccess)

        verify(transferDao).markSettled(eq(transfer.id), any())
    }

    private fun transfer(type: TransferType) = TransferEntity(
        id = type.name,
        type = type,
        amountSats = 50_000L,
        isSettled = false,
        createdAt = 1_000L,
    )

    private fun orderFundedBy(txid: String): IBtOrder {
        val fundingTx = FundingTx(id = txid, vout = 1uL)
        val channel = mock<IBtChannel> { on { this.fundingTx } doReturn fundingTx }
        return mock<IBtOrder> { on { this.channel } doReturn channel }
    }

    /** The payment as the activity list of a paired hardware wallet has it. */
    private suspend fun givenPayment(isTransfer: Boolean = true): OnchainActivity {
        val payment = OnchainActivity.create(
            walletId = "hardware-wallet",
            id = ID_PAYMENT,
            txType = PaymentType.SENT,
            txId = ID_PAYMENT,
            value = 50_000uL,
            fee = 0uL,
            address = "bc1qtest",
            timestamp = 1_000uL,
            isTransfer = isTransfer,
            channelId = null,
        )
        whenever(activityService.getWalletIds()).thenReturn(setOf(WalletScope.default, "hardware-wallet"))
        whenever(activityService.getOnchainActivityByTxId(ID_PAYMENT, WalletScope.default)).thenReturn(null)
        whenever(activityService.getOnchainActivityByTxId(ID_PAYMENT, "hardware-wallet")).thenReturn(payment)
        return payment
    }

    // MARK: - activeTransfers

    @Test
    fun `activeTransfers emits transfers from dao`() = test {
        val transfers = listOf(
            TransferEntity(
                id = "transfer1",
                type = TransferType.TO_SPENDING,
                amountSats = 50000L,
                isSettled = false,
                createdAt = 1000L,
            ),
            TransferEntity(
                id = "transfer2",
                type = TransferType.TO_SAVINGS,
                amountSats = 75000L,
                isSettled = false,
                createdAt = 2000L,
            ),
        )

        val transfersFlow = MutableStateFlow(transfers)
        whenever(transferDao.getActiveTransfers()).thenReturn(transfersFlow)

        // Create a new instance to use the updated flow
        val testSut = TransferRepo(
            bgDispatcher = testDispatcher,
            blocktankRepo = blocktankRepo,
            coreService = coreService,
            transferDao = transferDao,
            clock = clock,
            onchainEventPump = { onchainEventPump },
            backupRepo = { backupRepo },
            nodeRecordRepo = nodeRecordRepo,
        )

        testSut.activeTransfers.test {
            assertEquals(transfers, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    // MARK: - Helpers

    private fun setupClockNowMock(): Long = Clock.System.now()
        .also { whenever(clock.now()).thenReturn(it) }
        .epochSeconds
}
