package to.bitkit.ui.settings.lightning

import android.content.Context
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.FundingTx
import com.synonym.bitkitcore.IBtChannel
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.SortDirection
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.OutPoint
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.ext.create
import to.bitkit.ext.createChannelDetails
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.BlocktankState
import to.bitkit.repositories.LightningRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelDetailViewModelTest : BaseUnitTest() {

    private companion object {
        const val CHANNEL_ID = "channel-id"
        const val CLOSED_CHANNEL_ID = "closed-channel-id"
        const val ORDER_ID = "order-id"
        const val FUNDING_TXID = "funding-txid"
        const val TIMESTAMP = 1_700_000_000uL
    }

    private val context = mock<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val closedChannelsChanged = MutableStateFlow(0L)
    private val activitiesChanged = MutableStateFlow(0L)

    @Before
    fun setUp() {
        whenever(context.getString(R.string.lightning__connection)).thenReturn("Connection")
        whenever(lightningRepo.lastKnownChannels).thenReturn(
            MutableStateFlow(persistentListOf(createChannelDetails().copy(channelId = CHANNEL_ID)))
        )
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
        whenever(lightningRepo.closedChannelsChanged).thenReturn(closedChannelsChanged)
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        whenever {
            activityRepo.getClosedChannels(SortDirection.DESC)
        }.thenReturn(Result.success(emptyList()))
    }

    @Test
    fun `loads opening timestamp from hardware wallet transfer`() = test {
        val transferActivity = Activity.Onchain(
            OnchainActivity.create(
                walletId = "hardware-wallet",
                id = "funding-txid",
                txType = PaymentType.SENT,
                txId = "funding-txid",
                value = 100uL,
                fee = 1uL,
                address = "bc1qtest",
                timestamp = TIMESTAMP,
                isTransfer = true,
                channelId = CHANNEL_ID,
            )
        )
        whenever {
            activityRepo.getActivities(
                walletId = null,
                filter = ActivityFilter.ONCHAIN,
                txType = PaymentType.SENT,
            )
        }.thenReturn(Result.success(listOf(transferActivity)))
        val sut = createViewModel()

        sut.loadChannel(CHANNEL_ID)
        advanceUntilIdle()

        assertEquals(TIMESTAMP, sut.uiState.value.txTime)
        verify(activityRepo).getActivities(
            walletId = null,
            filter = ActivityFilter.ONCHAIN,
            txType = PaymentType.SENT,
        )
    }

    @Test
    fun `an order id opens the closed channel at the order's funding output`() = test {
        val orderChannel = mock<IBtChannel> { on { fundingTx } doReturn FundingTx(id = FUNDING_TXID, vout = 0uL) }
        val order = mock<IBtOrder>()
        whenever(order.id).thenReturn(ORDER_ID)
        whenever(order.channel).thenReturn(orderChannel)
        whenever { blocktankRepo.getOrder(ORDER_ID) }.thenReturn(Result.success(order))
        whenever { activityRepo.getClosedChannels(SortDirection.DESC) }
            .thenReturn(Result.success(listOf(closedChannel())))
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.thenReturn(Result.success(emptyList()))
        val sut = createViewModel()

        sut.loadChannel(ORDER_ID)
        advanceUntilIdle()

        val state = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(CLOSED_CHANNEL_ID, state.channel.details.channelId)
        assertTrue(sut.uiState.value.isClosedChannel)
    }

    @Test
    fun `an order's channel closing while the screen is open shows the closed channel and its opening date`() = test {
        val orderChannel = mock<IBtChannel> { on { fundingTx } doReturn FundingTx(id = FUNDING_TXID, vout = 0uL) }
        val order = mock<IBtOrder>()
        whenever(order.id).thenReturn(ORDER_ID)
        whenever(order.channel).thenReturn(orderChannel)
        whenever { blocktankRepo.getOrder(ORDER_ID) }.thenReturn(Result.success(order))
        val noClosedChannels = Result.success(emptyList<ClosedChannelDetails>())
        whenever { activityRepo.getClosedChannels(SortDirection.DESC) }
            .thenReturn(noClosedChannels, noClosedChannels, Result.success(listOf(closedChannel())))
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.thenReturn(Result.success(listOf(transferActivity(CLOSED_CHANNEL_ID))))
        whenever(lightningRepo.lastKnownChannels).thenReturn(MutableStateFlow(persistentListOf()))
        val sut = createViewModel()
        sut.loadChannel(ORDER_ID)
        advanceUntilIdle()
        val opening = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(ORDER_ID, opening.channel.details.channelId)
        assertFalse(sut.uiState.value.isClosedChannel)
        assertNull(sut.uiState.value.txTime)

        closedChannelsChanged.value = 1L
        advanceUntilIdle()

        val state = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(CLOSED_CHANNEL_ID, state.channel.details.channelId)
        assertTrue(sut.uiState.value.isClosedChannel)
        assertEquals(TIMESTAMP, sut.uiState.value.txTime)
    }

    @Test
    fun `an order's channel opening while the screen is open shows the channel and its opening date`() = test {
        val orderChannel = mock<IBtChannel> { on { fundingTx } doReturn FundingTx(id = FUNDING_TXID, vout = 0uL) }
        val order = mock<IBtOrder>()
        whenever(order.id).thenReturn(ORDER_ID)
        whenever(order.channel).thenReturn(orderChannel)
        whenever { blocktankRepo.getOrder(ORDER_ID) }.thenReturn(Result.success(order))
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.thenReturn(Result.success(listOf(transferActivity(CHANNEL_ID))))
        val channels = MutableStateFlow(persistentListOf<ChannelDetails>())
        whenever(lightningRepo.lastKnownChannels).thenReturn(channels)
        val sut = createViewModel()
        sut.loadChannel(ORDER_ID)
        advanceUntilIdle()
        assertNull(sut.uiState.value.txTime)

        channels.value = persistentListOf(
            createChannelDetails().copy(channelId = CHANNEL_ID, fundingTxo = OutPoint(txid = FUNDING_TXID, vout = 0u))
        )
        advanceUntilIdle()

        val state = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(CHANNEL_ID, state.channel.details.channelId)
        assertEquals(TIMESTAMP, sut.uiState.value.txTime)
    }

    @Test
    fun `the opening date shows once the transfer activity is saved after the channel`() = test {
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.thenReturn(
            Result.success(emptyList()),
            Result.success(emptyList()),
            Result.success(listOf(transferActivity(CHANNEL_ID))),
        )
        val sut = createViewModel()
        sut.loadChannel(CHANNEL_ID)
        advanceUntilIdle()
        assertNull(sut.uiState.value.txTime)

        activitiesChanged.value = 1L
        advanceUntilIdle()

        assertEquals(TIMESTAMP, sut.uiState.value.txTime)
    }

    @Test
    fun `an activity saved during the opening date lookup restarts it`() = test {
        val firstLookup = CompletableDeferred<Unit>()
        var lookups = 0
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.doSuspendableAnswer {
            lookups++
            if (lookups == 1) {
                firstLookup.await()
                Result.success(emptyList())
            } else {
                Result.success(listOf(transferActivity(CHANNEL_ID)))
            }
        }
        val sut = createViewModel()
        sut.loadChannel(CHANNEL_ID)
        advanceUntilIdle()

        activitiesChanged.value = 1L
        firstLookup.complete(Unit)
        advanceUntilIdle()

        assertEquals(TIMESTAMP, sut.uiState.value.txTime)
    }

    @Test
    fun `a channel leaving the open list before its close is saved stays shown`() = test {
        whenever {
            activityRepo.getActivities(walletId = null, filter = ActivityFilter.ONCHAIN, txType = PaymentType.SENT)
        }.thenReturn(Result.success(emptyList()))
        val channels = MutableStateFlow(persistentListOf(createChannelDetails().copy(channelId = CHANNEL_ID)))
        whenever(lightningRepo.lastKnownChannels).thenReturn(channels)
        val sut = createViewModel()
        sut.loadChannel(CHANNEL_ID)
        advanceUntilIdle()

        channels.value = persistentListOf()
        advanceUntilIdle()

        val state = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(CHANNEL_ID, state.channel.details.channelId)
    }

    private fun transferActivity(channelId: String) = Activity.Onchain(
        OnchainActivity.create(
            walletId = "wallet",
            id = FUNDING_TXID,
            txType = PaymentType.SENT,
            txId = FUNDING_TXID,
            value = 100uL,
            fee = 1uL,
            address = "bc1qtest",
            timestamp = TIMESTAMP,
            isTransfer = true,
            channelId = channelId,
        )
    )

    private fun closedChannel() = ClosedChannelDetails(
        channelId = CLOSED_CHANNEL_ID,
        counterpartyNodeId = "nodeId",
        fundingTxoTxid = FUNDING_TXID,
        fundingTxoIndex = 0u,
        channelValueSats = 100_000u,
        closedAt = 0u,
        outboundCapacityMsat = 0u,
        inboundCapacityMsat = 0u,
        counterpartyUnspendablePunishmentReserve = 0u,
        unspendablePunishmentReserve = 0u,
        forwardingFeeProportionalMillionths = 0u,
        forwardingFeeBaseMsat = 0u,
        channelName = "channel",
        channelClosureReason = "",
    )

    private fun createViewModel() = ChannelDetailViewModel(
        context = context,
        lightningRepo = lightningRepo,
        blocktankRepo = blocktankRepo,
        activityRepo = activityRepo,
    )
}
