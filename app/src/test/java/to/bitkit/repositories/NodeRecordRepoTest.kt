package to.bitkit.repositories

import com.synonym.bitkitcore.BtOrderState2
import com.synonym.bitkitcore.FundingTx
import com.synonym.bitkitcore.IBtChannel
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.entities.TransferEntity
import to.bitkit.models.NodeChannels
import to.bitkit.models.NodeRecord
import to.bitkit.models.SavedSpending
import to.bitkit.models.TransferType
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.services.ActivityService
import to.bitkit.services.BlocktankService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class NodeRecordRepoTest : BaseUnitTest() {
    private val cache = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cache }
    private val activityService = mock<ActivityService>()
    private val blocktankService = mock<BlocktankService>()
    private val coreService = mock<CoreService> {
        on { activity } doReturn activityService
        on { blocktank } doReturn blocktankService
    }
    private val vssBackupClientLdk = mock<VssBackupClientLdk>()

    private lateinit var sut: NodeRecordRepo

    @Before
    fun setUp() {
        whenever { cacheStore.update(any()) }.thenAnswer {
            cache.value = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cache.value)
        }
        givenOrders()
        givenEntries()
        whenever { activityService.closedChannelFundings() }.thenReturn(emptyMap())
        sut = newRepo()
    }

    @Test
    fun `a paid order and an open transfer without a channel are recorded once each`() = test {
        givenOrders(
            order("paid", BtOrderState2.PAID),
            order("paid with channel", BtOrderState2.PAID, fundingTxid = TXID_A),
            order("created", BtOrderState2.CREATED),
            order("executed", BtOrderState2.EXECUTED, fundingTxid = TXID_B),
        )

        sut.recordOrders(
            listOf(
                transfer(orderId = "paid"),
                transfer(orderId = "of the transfer"),
                transfer(orderId = "executed"),
                transfer(orderId = "with a channel", channelId = "channel"),
                transfer(orderId = null),
            ),
        )

        assertEquals(listOf("paid", "of the transfer"), record()?.paidOrdersWithoutChannel)
    }

    @Test
    fun `an order that a later merge brings is added, and nothing is written without a new one`() = test {
        val spending = SavedSpending(totalSats = 9_000uL, foundAt = 100L)
        val channels = NodeChannels(entries = 1, open = 1, notBlocktank = 0, unknownOrigin = 0)
        cache.value = AppCacheData(nodeRecord = NodeRecord(spending = spending, channels = channels))
        sut.recordOrders(emptyList())
        assertEquals(emptyList(), record()?.paidOrdersWithoutChannel)

        sut.recordOrders(listOf(transfer(orderId = "merged")))
        repeat(2) { sut.recordOrders(emptyList()) }
        sut.recordOrders(listOf(transfer(orderId = "later"), transfer(orderId = "merged")))

        assertEquals(NodeRecord(spending, channels, listOf("merged", "later")), record())
        verifyBlocking(cacheStore, times(3)) { update(any()) }
    }

    @Test
    fun `the channels the node still had are recorded beside what is there`() = test {
        val spending = SavedSpending(totalSats = 9_000uL, foundAt = 100L)
        cache.value = AppCacheData(nodeRecord = NodeRecord(spending = spending))
        givenOrders(order("order", BtOrderState2.EXECUTED, fundingTxid = TXID_A.uppercase()))
        givenEntries(entry(TXID_B))
        whenever { activityService.closedChannelFundings() }
            .thenReturn(mapOf(OnchainOutpoint(TXID_C.uppercase(), 1u) to "closed"))
        givenNames(Result.success(listOf("${TXID_A}_0", "${TXID_B}_0", "${TXID_C}_1", "${TXID_D}_0", "other")))

        sut.recordChannels()
        advanceUntilIdle()

        val channels = NodeChannels(entries = 5, open = 4, notBlocktank = 1, unknownOrigin = 1)
        assertEquals(NodeRecord(spending = spending, channels = channels), record())
    }

    @Test
    fun `a backup server that is away is asked again at the next start, and not after it answered`() = test {
        givenNames(Result.failure(IllegalStateException("away")))
        sut.recordChannels()
        sut.recordChannels()
        advanceUntilIdle()
        assertNull(record()?.channels)
        verifyBlocking(vssBackupClientLdk, times(1)) { listMonitorNames(any()) }

        givenNames(Result.success(emptyList()))
        newRepo().recordChannels()
        advanceUntilIdle()
        assertEquals(NodeChannels(0, 0, 0, 0), record()?.channels)

        newRepo().recordChannels()
        advanceUntilIdle()
        verifyBlocking(vssBackupClientLdk, times(2)) { listMonitorNames(any()) }
        verifyBlocking(vssBackupClientLdk, never()) { deleteObject(any(), any()) }
    }

    @Test
    fun `the funding of a channel is read from the name of its entry`() {
        assertEquals(OnchainOutpoint(TXID_A, 7u), channelFundingOf("${TXID_A.uppercase()}_7"))

        for (name in listOf("", TXID_A, "${TXID_A}_", "${TXID_A}_x", "${TXID_A}_99999999999", "x${TXID_A}_0", "ab_0")) {
            assertNull(channelFundingOf(name), name)
        }
    }

    private fun newRepo() = NodeRecordRepo(
        bgDispatcher = testDispatcher,
        cacheStore = cacheStore,
        coreService = coreService,
        vssBackupClientLdk = vssBackupClientLdk,
        vssClients = VssClientCoordinator(),
    )

    private suspend fun record() = cacheStore.data.first().nodeRecord

    private fun givenNames(names: Result<List<String>>) =
        whenever { vssBackupClientLdk.listMonitorNames(any()) }.thenReturn(names)

    private fun givenOrders(vararg orders: IBtOrder) =
        whenever { blocktankService.orders(anyOrNull(), anyOrNull(), any()) }.thenReturn(orders.toList())

    private fun givenEntries(vararg entries: IcJitEntry) =
        whenever { blocktankService.cjitEntries(anyOrNull(), anyOrNull(), any()) }.thenReturn(entries.toList())

    private fun order(id: String, state: BtOrderState2, fundingTxid: String? = null): IBtOrder {
        val channel = fundingTxid?.let(::channel)
        return mock {
            on { this.id } doReturn id
            on { state2 } doReturn state
            on { this.channel } doReturn channel
        }
    }

    private fun entry(fundingTxid: String): IcJitEntry {
        val channel = channel(fundingTxid)
        return mock { on { this.channel } doReturn channel }
    }

    private fun channel(fundingTxid: String): IBtChannel {
        val funding = FundingTx(id = fundingTxid, vout = 0uL)
        return mock { on { fundingTx } doReturn funding }
    }

    private fun transfer(orderId: String?, channelId: String? = null) = TransferEntity(
        id = "transfer-$orderId",
        type = TransferType.TO_SPENDING,
        amountSats = 1_000L,
        channelId = channelId,
        lspOrderId = orderId,
        isSettled = false,
        createdAt = 1L,
    )

    private companion object {
        val TXID_A = "a1".repeat(32)
        val TXID_B = "b2".repeat(32)
        val TXID_C = "c3".repeat(32)
        val TXID_D = "d4".repeat(32)
    }
}
