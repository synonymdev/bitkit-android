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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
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

    @Before
    fun setUp() {
        whenever(context.getString(R.string.lightning__connection)).thenReturn("Connection")
        whenever(lightningRepo.lastKnownChannels).thenReturn(
            MutableStateFlow(persistentListOf(createChannelDetails().copy(channelId = CHANNEL_ID)))
        )
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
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
    fun `an order's channel closing while the screen is open shows the closed channel`() = test {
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
        }.thenReturn(Result.success(emptyList()))
        whenever(lightningRepo.lastKnownChannels).thenReturn(MutableStateFlow(persistentListOf()))
        val blocktankState = MutableStateFlow(BlocktankState())
        whenever(blocktankRepo.blocktankState).thenReturn(blocktankState)
        val sut = createViewModel()
        sut.loadChannel(ORDER_ID)
        advanceUntilIdle()
        val opening = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(ORDER_ID, opening.channel.details.channelId)
        assertFalse(sut.uiState.value.isClosedChannel)

        blocktankState.value = BlocktankState(info = mock())
        advanceUntilIdle()

        val state = assertIs<ChannelLoadState.Success>(sut.uiState.value.channelLoadState)
        assertEquals(CLOSED_CHANNEL_ID, state.channel.details.channelId)
        assertTrue(sut.uiState.value.isClosedChannel)
    }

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
